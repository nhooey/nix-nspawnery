(ns nix-nspawnery.catalog
  "Loads and cross-validates the Citena-backed `citena/` manifests and
  `citena/backends.yaml` with universal `citena.privacy` redaction."
  (:require
   [babashka.fs :as bfs]
   [citena.api :as citena-api]
   [citena.hash :as chash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.shell.fs :as citena-fs]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.error :as me]))

(def ^:private non-empty-string [:string {:min 1}])

(def ^:private host-os-enum [:enum "linux" "darwin"])

(def ^:private config-manager-enum
  [:enum "nixos" "non-nixos-linux" "nix-darwin" "vanilla-macos-determinate" "vanilla-macos-upstream"])

(def ^:private disposition-enum
  [:enum "included" "omitted" "rejected" "superseded"])

(def ^:private recommendation-enum
  [:enum "recommended" "alternative" "rejected"])

(def backends-schema
  "Closed Malli schema mirroring `schemas/backends.template.yaml`."
  (m/schema
   [:map {:closed true}
    [:schema_version [:= 1]]
    [:host_nspawn_caveats
     [:vector {:min 1}
      [:map {:closed true}
       [:id non-empty-string]
       [:summary non-empty-string]
       [:witness_ids [:vector {:min 1} non-empty-string]]]]]
    [:backends
     [:vector {:min 1}
      [:map {:closed true}
       [:id [:re #"^[a-z0-9-]+$"]]
       [:name non-empty-string]
       [:host_os [:vector {:min 1} host-os-enum]]
       [:config_managers [:vector {:min 1} config-manager-enum]]
       [:disposition disposition-enum]
       [:recommendation {:optional true} recommendation-enum]
       [:rank [:int {:min 1}]]
       [:summary non-empty-string]
       [:empirical_timing {:optional true} [:maybe non-empty-string]]
       [:caveats [:vector {:min 1} non-empty-string]]
       [:rejection_reason {:optional true} [:maybe non-empty-string]]
       [:citation_ids [:vector non-empty-string]]
       [:witness_ids [:vector non-empty-string]]
       [:plan_template non-empty-string]]]]]))

(defn parse-backends-yaml
  "Parses and schema-validates `backends.yaml` text."
  [yaml-text]
  (result/let-ok [parsed (yaml/parse-string yaml-text)]
    (let [kw (walk/keywordize-keys parsed)]
      (if (m/validate backends-schema kw)
        (result/ok kw)
        (result/err :catalog/invalid-backends
                    (str "Invalid backends.yaml: "
                         (pr-str (me/humanize (m/explain backends-schema kw))))
                    [:backends])))))

(defn- unwrap-sources-map
  [sources-catalog]
  (if (map? (:sources sources-catalog))
    (:sources sources-catalog)
    (or sources-catalog {})))

(defn extract-witness-index
  "Builds `{witness-id -> {:source-id ... :witness ...}}` from a loaded Citena
  project's `:sources` map."
  [sources-catalog]
  (reduce-kv (fn [acc source-id entry]
               (let [sid (if (keyword? source-id) (name source-id) (str source-id))
                     witness (:witness entry)
                     wid (or (:witness_id witness) sid)]
                 (if (and witness wid)
                   (assoc acc wid {:source-id sid :witness witness})
                   acc)))
             {}
             (unwrap-sources-map sources-catalog)))

(defn extract-source-ids
  "Returns the set of string source IDs declared in `sources-catalog`."
  [sources-catalog]
  (into #{}
        (map (fn [k] (if (keyword? k) (name k) (str k))))
        (keys (unwrap-sources-map sources-catalog))))

(defn- public-witness?
  [witness]
  (and (= :public (:visibility witness))
       (not= :local_file (:kind witness))
       (not (true? (:private witness)))
       (not (true? (:copyrighted witness)))))

(defn- check-witness-ref
  [witnesses wid {:keys [missing-code non-public-code label path]}]
  (if-let [{:keys [witness]} (get witnesses wid)]
    (when-not (public-witness? witness)
      {:code non-public-code
       :severity :error
       :message (str label " references non-public witness `" wid "`")
       :path path})
    {:code missing-code
     :severity :error
     :message (str label " references unknown witness_id `" wid "`")
     :path path}))

(defn referential-integrity-policy-check
  "Returns a `citena.api/verify` `:policy-checks` function confirming that every
  `citation_ids` entry in `backends-doc` exists in `sources.yaml` and every
  `witness_ids` entry across both `backends` and `host_nspawn_caveats` exists in
  `sources.yaml` with `visibility: public` and non-private/non-local_file status."
  [backends-doc sources-catalog]
  (fn [_graph _drift-report _ledger-report _opts]
    (let [source-ids (extract-source-ids sources-catalog)
          witnesses (extract-witness-index sources-catalog)
          backend-findings
          (for [b (:backends backends-doc)
                :let [bid (:id b)]
                finding
                (concat
                 (keep (fn [cid]
                         (when-not (contains? source-ids cid)
                           {:code :policy/missing-backend-citation
                            :severity :error
                            :message (str "Backend `" bid "` references unknown source_id `" cid "`")
                            :path [:backends bid :citation_ids cid]}))
                       (:citation_ids b))
                 (keep (fn [wid]
                         (check-witness-ref witnesses wid
                                            {:missing-code :policy/missing-backend-witness
                                             :non-public-code :policy/non-public-backend-witness
                                             :label (str "Backend `" bid "`")
                                             :path [:backends bid :witness_ids wid]}))
                       (:witness_ids b)))]
            finding)
          caveat-findings
          (for [c (:host_nspawn_caveats backends-doc)
                wid (:witness_ids c)
                :let [finding (check-witness-ref witnesses wid
                                                 {:missing-code :policy/missing-caveat-witness
                                                  :non-public-code :policy/non-public-caveat-witness
                                                  :label (str "Host nspawn caveat `" (:id c) "`")
                                                  :path [:host_nspawn_caveats (:id c) :witness_ids wid]})]
                :when (some? finding)]
            finding)]
      (vec (concat backend-findings caveat-findings)))))

(defn- read-bundled-catalog
  []
  (let [read-res (fn [rel]
                   (when-let [u (or (io/resource (str "nix-nspawnery/citena/" rel))
                                    (io/resource rel))]
                     (slurp u :encoding "UTF-8")))]
    (if-let [backends-yaml (read-res "backends.yaml")]
      (let [citena-raw (read-res "citena.yaml")
            citena-res (if citena-raw
                         (yaml/parse-string citena-raw)
                         (result/ok nil))]
        (result/let-ok [citena-cfg citena-res]
          (let [raw-files (cond-> {}
                            (some? (read-res "sources.yaml")) (assoc "sources.yaml" (read-res "sources.yaml"))
                            (some? (read-res "citations.yaml")) (assoc "citations.yaml" (read-res "citations.yaml"))
                            (some? (read-res "ledger.yaml")) (assoc "ledgers/0000.yaml" (read-res "ledger.yaml")))]
            (result/ok {:backends-yaml backends-yaml
                        :raw-project (cond-> {:raw-files raw-files}
                                       (some? citena-cfg) (assoc :defaults citena-cfg))}))))
      (result/err :catalog/not-found
                  "No citena directory found and no bundled citena resources present"))))

(defn load-catalog-from-maps
  "Pure loader validating an in-memory `{:backends-yaml ... :raw-project ...}`
  (or pre-loaded `:project` + `:source-store` from `citena.shell.fs/load-project-dir`)
  via `citena.api/load-project` and `citena.privacy/redact-provenance`."
  [{:keys [backends-yaml raw-project project source-store]}]
  (result/let-ok [backends-doc (parse-backends-yaml backends-yaml)
                  proj (if (some? project)
                         (result/ok project)
                         (citena-api/load-project raw-project))
                  :let [sources-cat (:sources proj)
                        check-fn (referential-integrity-policy-check backends-doc sources-cat)
                        findings (check-fn (:graph proj) nil nil {})]]
    (if (seq findings)
      (result/errors (mapv (fn [{:keys [code message path]}]
                             (result/error code message path))
                           findings))
      (result/ok (cond-> (privacy/redact-provenance
                          {:backends (vec (sort-by :rank (:backends backends-doc)))
                           :host-nspawn-caveats (:host_nspawn_caveats backends-doc)
                           :project proj
                           :raw-project raw-project
                           :witnesses (extract-witness-index sources-cat)
                           :source-ids (extract-source-ids sources-cat)}
                          {:show-private false})
                   (some? source-store) (assoc :source-store source-store))))))

(defn load-catalog
  "Loads `citena/` from `catalog-dir` on disk via `citena.shell.fs/load-project-dir`
  (auto-mounting `citena/snapshots/`). Falls back to bundled classpath resources
  only when `:allow-bundled-fallback?` is true (default), so explicit missing
  `--catalog` paths return `:catalog/not-found`."
  ([]
   (load-catalog "citena" {:allow-bundled-fallback? true}))
  ([catalog-dir]
   (load-catalog catalog-dir {:allow-bundled-fallback? true}))
  ([catalog-dir {:keys [allow-bundled-fallback?]
                 :or {allow-bundled-fallback? true}}]
   (if (and catalog-dir (bfs/exists? (bfs/path catalog-dir "backends.yaml")))
     (result/let-ok [backends-yaml (citena-fs/read-utf8-file (str (bfs/path catalog-dir "backends.yaml")))
                     loaded (citena-fs/load-project-dir catalog-dir {})]
       (load-catalog-from-maps {:backends-yaml backends-yaml
                                :raw-project (:raw-project loaded)
                                :project (:project loaded)
                                :source-store (:source-store loaded)}))
     (if allow-bundled-fallback?
       (result/let-ok [bundled (read-bundled-catalog)]
         (load-catalog-from-maps bundled))
       (result/err :catalog/not-found
                   (str "Catalog directory not found or missing `backends.yaml`: " catalog-dir)
                   [:catalog_dir])))))

(defn backends-for-host
  "Filters catalog backends applicable to `host-os` (`\"linux\"` or `\"darwin\"`),
  preserving deterministic rank order and keeping both `included` and `rejected`
  dispositions so users see rejected alternatives with rationale."
  [catalog host-os]
  (let [os-str (if (keyword? host-os) (name host-os) (str host-os))]
    (->> (:backends catalog)
         (filter (fn [b] (some #{os-str} (:host_os b))))
         (sort-by (juxt :rank :id))
         vec)))

(defn included-backends-for-host
  "Returns ranked `included` backends applicable to `(host-os, config-manager)`."
  [catalog host-os config-manager]
  (let [os-str (if (keyword? host-os) (name host-os) (str host-os))
        cm-str (if (keyword? config-manager) (name config-manager) (str config-manager))]
    (->> (:backends catalog)
         (filter (fn [b]
                   (and (= "included" (:disposition b))
                        (some #{os-str} (:host_os b))
                        (some #{cm-str} (:config_managers b)))))
         (sort-by (juxt :rank :id))
         vec)))

(defn find-backend
  "Finds a backend entry by string ID in `catalog`, or returns nil."
  [catalog backend-id]
  (some #(when (= backend-id (:id %)) %) (:backends catalog)))

(defn- verify-ledger-artifact-hashes
  [catalog-dir project]
  (let [repo-root (or (bfs/parent (bfs/absolutize (bfs/path catalog-dir)))
                      (bfs/path "."))
        entries (mapcat :entries (:ledgers project))
        findings
        (for [entry entries
              [rel expected] (:artifact_hashes entry)
              :let [rel-str (if (keyword? rel) (name rel) (str rel))
                    target (bfs/path repo-root rel-str)]
              :let [err (cond
                          (not (bfs/exists? target))
                          {:code :policy/missing-ledger-artifact
                           :severity :error
                           :message (str "Ledger entry `" (:id entry) "` artifact not found: " rel-str)
                           :path [:ledgers (:id entry) :artifact_hashes rel-str]}

                          :else
                          (let [actual (chash/sha256-bytes (bfs/read-all-bytes target))]
                            (when (not= expected actual)
                              {:code :policy/ledger-artifact-hash-mismatch
                               :severity :error
                               :message (str "Ledger entry `" (:id entry) "` hash mismatch for `" rel-str
                                             "` (expected " expected ", observed " actual ")")
                               :path [:ledgers (:id entry) :artifact_hashes rel-str]})))]
              :when (some? err)]
          err)]
    (vec findings)))

(defn verify-catalog
  "Runs full offline `citena.api/verify` (`--public-only --strict`) using the
  auto-mounted `citena/snapshots/` store from `citena.shell.fs/load-project-dir`,
  plus custom referential-integrity and ledger `artifact_hashes` `:policy-checks`."
  [catalog-dir]
  (result/let-ok [cat (load-catalog catalog-dir {:allow-bundled-fallback? false})
                  :let [backends-doc {:schema_version 1
                                      :backends (:backends cat)
                                      :host_nspawn_caveats (:host-nspawn-caveats cat)}
                        ref-policy-fn (referential-integrity-policy-check
                                       backends-doc
                                       (get-in cat [:project :sources]))
                        artifact-policy-fn (fn [_g _d _l _o]
                                             (verify-ledger-artifact-hashes catalog-dir (:project cat)))]
                  verify-res (citena-api/verify
                              (:project cat)
                              {:strict? true
                               :public-only? true
                               :source-store (:source-store cat)
                               :policy-checks [ref-policy-fn artifact-policy-fn]})]
    (if (:passed verify-res)
      (result/ok verify-res)
      (result/err :catalog/verify-failed
                  (str "Catalog verification failed: " (pr-str (:failures verify-res))
                       " findings=" (pr-str (:policy_findings verify-res)))))))

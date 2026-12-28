(ns nix-nspawnery.compose
  "Single-source README composer and offline Citena policy verifier combining
  `citena/document.yaml` (`citena.api/build`) with `citena/backends.yaml`."
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [citena.api :as citena-api]
   [citena.hash :as chash]
   [citena.result :as result]
   [clojure.string :as string]
   [nix-nspawnery.catalog :as catalog]))

(def ^:private matrix-start-marker "<!-- BEGIN:NIX-NSPAWNERY-BACKEND-MATRIX -->")
(def ^:private matrix-end-marker "<!-- END:NIX-NSPAWNERY-BACKEND-MATRIX -->")

(defn- escape-cell
  [s]
  (-> (str (or s "—"))
      (string/replace "|" "\\|")
      (string/replace "\n" " ")))

(defn- render-backend-table
  [heading backends]
  (let [header (str "### " heading "\n\n"
                    "| Backend | Disposition | Empirical timing | Summary & caveats | Citena keys |\n"
                    "| --- | --- | --- | --- | --- |")
        rows (map (fn [{:keys [id name disposition recommendation empirical_timing
                               summary rejection_reason caveats citation_ids witness_ids]}]
                    (let [disp (if (= "rejected" disposition)
                                 "`rejected`"
                                 (str "`" disposition "` (" (or recommendation "alternative") ")"))
                          timing (or empirical_timing "—")
                          all-caveats (string/join " " caveats)
                          detail (if (= "rejected" disposition)
                                   (str (or rejection_reason summary)
                                        (when (seq caveats) (str " Caveats: " all-caveats)))
                                   (str summary " Caveats: " all-caveats))
                          keys-str (string/join ", "
                                                (map #(str "`" % "`")
                                                     (sort (concat citation_ids witness_ids))))]
                      (str "| `" id "` (" (escape-cell name) ") | "
                           disp " | "
                           (escape-cell timing) " | "
                           (escape-cell detail) " | "
                           keys-str " |")))
                  backends)]
    (string/join "\n" (cons header rows))))

(defn- render-caveats-list
  [caveats]
  (let [items (map (fn [{:keys [id summary witness_ids]}]
                     (str "- **`" id "`:** " summary " ("
                          (string/join ", " (map #(str "`" % "`") (sort witness_ids)))
                          ")"))
                   caveats)]
    (str "### Host-level `systemd-nspawn` and kernel constraints\n\n"
         (string/join "\n" items))))

(defn- render-witness-footnotes
  [witnesses]
  (let [entries (->> witnesses
                     (sort-by key)
                     (map (fn [[wid {:keys [source-id witness]}]]
                            (let [url (:presentation_url witness)]
                              (str "- **`" wid "` (`" source-id "`):** "
                                   (if url
                                     (str "Upstream source [" source-id "](" url ").")
                                     (str "Sanitized empirical `" (name (:kind witness)) "` baseline (`"
                                          (:experiment_id witness) "`).")))))))]
    (str "### Anchored sources and witnesses\n\n"
         (string/join "\n" entries))))

(defn render-backend-matrix-markdown
  "Renders the deterministic single-source Markdown section injected into
  `README.md` from `catalog/backends.yaml` and `catalog/sources.yaml`."
  [cat]
  (let [linux-backends (catalog/backends-for-host cat :linux)
        darwin-backends (catalog/backends-for-host cat :darwin)]
    (string/join
     "\n\n"
     [(render-backend-table "Linux backends" linux-backends)
      (render-backend-table "macOS backends" darwin-backends)
      (render-caveats-list (:host-nspawn-caveats cat))
      (render-witness-footnotes (:witnesses cat))])))

(defn- inject-matrix
  [base-markdown matrix-markdown]
  (let [start-idx (string/index-of base-markdown matrix-start-marker)
        end-idx (string/index-of base-markdown matrix-end-marker)]
    (if (and start-idx end-idx (< start-idx end-idx))
      (str (subs base-markdown 0 start-idx)
           matrix-markdown
           (subs base-markdown (+ end-idx (count matrix-end-marker))))
      (str (string/trimr base-markdown) "\n\n" matrix-markdown "\n"))))

(defn- normalize-readme
  [s]
  (-> s
      (string/replace #"\n{3,}" "\n\n")
      (string/trimr)
      (str "\n")))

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
  (result/let-ok [cat (catalog/load-catalog catalog-dir {:allow-bundled-fallback? false})
                  :let [backends-doc {:schema_version 1
                                      :backends (:backends cat)
                                      :host_nspawn_caveats (:host-nspawn-caveats cat)}
                        ref-policy-fn (catalog/referential-integrity-policy-check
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
    (if (:passed? verify-res)
      (result/ok verify-res)
      (result/err :catalog/verify-failed
                  (str "Catalog verification failed: " (pr-str (:failures verify-res))
                       " findings=" (pr-str (:policy_findings verify-res)))))))

(defn compose-readme
  "Composes the deterministic `README.md` content from `catalog-dir` via
  `citena.api/build` `:primary-output` `:transform`."
  [catalog-dir]
  (result/let-ok [cat (catalog/load-catalog catalog-dir {:allow-bundled-fallback? false})
                  :let [matrix-md (render-backend-matrix-markdown cat)]
                  built (citena-api/build
                         (:project cat)
                         {:primary-output {:path "README.md"
                                           :transform (fn [content _ctx]
                                                        (normalize-readme
                                                         (inject-matrix content matrix-md)))}
                          :emit-primary? true
                          :emit-rationale? false
                          :emit-provenance? false
                          :require-synth? false})]
    (if-let [readme (get-in built [:files "README.md"])]
      (result/ok readme)
      (result/err :compose/missing-output "citena.api/build did not emit README.md"))))

(defn line-diff-summary
  "Returns a readable unified-style delta between `existing` and `expected`
  strings for `--check` failure diagnostics."
  [existing expected]
  (let [old-lines (string/split-lines (or existing ""))
        new-lines (string/split-lines (or expected ""))
        max-len (max (count old-lines) (count new-lines))]
    (->> (range max-len)
         (keep (fn [idx]
                 (let [o (nth old-lines idx nil)
                       n (nth new-lines idx nil)]
                   (when (not= o n)
                     (str "line " (inc idx) ":\n"
                          (when (some? o) (str "  - " o "\n"))
                          (when (some? n) (str "  + " n)))))))
         (take 12)
         (string/join "\n"))))

(def ^:private cli-spec
  {:catalog {:default "citena" :desc "Citena project directory path"}
   :out {:default "README.md" :desc "Target README output path"}
   :check {:coerce :boolean :default false :desc "Exit 1 if --out differs from composed README without writing"}
   :verify {:coerce :boolean :default true :desc "Run full offline Citena policy + drift verification"}})

(defn -main
  [& args]
  (let [parsed (try
                 (cli/parse-args args {:spec cli-spec
                                       :restrict (set (keys cli-spec))})
                 (catch clojure.lang.ExceptionInfo ex
                   (binding [*out* *err*]
                     (println "error:" (.getMessage ex)))
                   (System/exit 2)))
        {:keys [opts] leftover :args} parsed]
    (when (seq leftover)
      (binding [*out* *err*]
        (println "error: unexpected positional arguments:" (string/join " " leftover)))
      (System/exit 2))
    (let [catalog-dir (:catalog opts)
          out-path (:out opts)
          check? (:check opts)
          verify? (:verify opts)]
      (when verify?
        (let [v (verify-catalog catalog-dir)]
          (when (result/err? v)
            (binding [*out* *err*]
              (doseq [e (:errors v)]
                (println "error:" (:message e))))
            (System/exit 1))))
      (let [res (compose-readme catalog-dir)]
        (if (result/err? res)
          (do
            (binding [*out* *err*]
              (doseq [e (:errors res)]
                (println "error:" (:message e))))
            (System/exit 2))
          (let [rendered (:value res)]
            (if check?
              (let [existing (when (bfs/exists? out-path)
                               (slurp out-path :encoding "UTF-8"))]
                (if (= existing rendered)
                  (do
                    (println "compose-readme --check: OK")
                    (System/exit 0))
                  (do
                    (binding [*out* *err*]
                      (println (str "compose-readme --check: FAILED (" out-path " differs from catalog; run tools/compose-readme)"))
                      (println (line-diff-summary existing rendered)))
                    (System/exit 1))))
              (do
                (spit out-path rendered :encoding "UTF-8")
                (println (str "Composed " out-path " from " catalog-dir))
                (System/exit 0)))))))))

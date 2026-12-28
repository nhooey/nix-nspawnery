(ns nix-nspawnery.defaults
  "Loads shipped defaults from `resources/nix-nspawnery/defaults.yaml`, merges
  sparse user/env/flag overrides with recursive map merge and whole-vector
  replacement, tracks per-leaf provenance, and validates against a closed
  Malli schema with closest-key suggestions."
  (:require
   [citena.result :as result]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [malli.core :as m]
   [malli.error :as me]
   [medley.core :as medley]))

(def ^:private defaults-resource "nix-nspawnery/defaults.yaml")

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private pos-int
  [:int {:min 1}])

(def ^:private port-int
  [:int {:min 1 :max 65535}])

(def config-schema
  "Closed Malli schema mirroring `resources/nix-nspawnery/defaults.yaml`."
  (m/schema
   [:map {:closed true}
    [:backend [:maybe non-empty-string]]
    [:catalog_dir non-empty-string]
    [:format [:enum "tree" "json"]]
    [:nix
     [:map {:closed true}
      [:flake_ref non-empty-string]
      [:linux_system [:enum "auto" "aarch64-linux" "x86_64-linux"]]
      [:smoke_attr non-empty-string]
      [:cores pos-int]
      [:max_jobs pos-int]]]
    [:builder
     [:map {:closed true}
      [:name non-empty-string]
      [:ssh_user non-empty-string]
      [:host_name non-empty-string]
      [:port port-int]
      [:ssh_key [:maybe non-empty-string]]
      [:known_hosts_file [:maybe non-empty-string]]
      [:speed_factor pos-int]
      [:systems [:vector {:min 1} [:enum "aarch64-linux" "x86_64-linux"]]]
      [:supported_features [:vector {:min 1} non-empty-string]]]]
    [:probe
     [:map {:closed true}
      [:timeout_seconds pos-int]
      [:max_output_bytes pos-int]
      [:ssh_connect_timeout_seconds pos-int]
      [:wake_stopped_vms :boolean]]]
    [:verify
     [:map {:closed true}
      [:timeout_seconds pos-int]
      [:max_output_bytes pos-int]]]]))

(defn- derive-allowed-keys
  "Derives `{path-vec -> #{allowed-keyword ...}}` recursively from `schema` so
  closest-key suggestions never drift from `config-schema`."
  ([schema]
   (derive-allowed-keys schema []))
  ([schema path]
   (if (= :map (m/type schema))
     (let [entries (m/children schema)
           keys-here (into #{} (map first) entries)]
       (reduce (fn [acc [k _props child-schema]]
                 (merge acc (derive-allowed-keys child-schema (conj path k))))
               {path keys-here}
               entries))
     {})))

(def ^:private allowed-keys-by-path
  (derive-allowed-keys config-schema))

(defn- levenshtein
  [^String a ^String b]
  (let [la (count a)
        lb (count b)]
    (cond
      (zero? la) lb
      (zero? lb) la
      :else
      (loop [i 1
             prev (vec (range (inc lb)))]
        (if (> i la)
          (peek prev)
          (let [ca (.charAt a (dec i))
                curr (reduce (fn [row j]
                               (let [cost (if (= ca (.charAt b (dec j))) 0 1)
                                     del (inc (nth prev j))
                                     ins (inc (peek row))
                                     sub (+ (nth prev (dec j)) cost)]
                                 (conj row (min del ins sub))))
                             [i]
                             (range 1 (inc lb)))]
            (recur (inc i) curr)))))))

(defn closest-key
  "Returns the closest allowed keyword name for `unknown-key` within edit
  distance `<= 3`, or nil when no close candidate exists."
  [unknown-key allowed-keys]
  (let [target (name unknown-key)
        candidates (->> allowed-keys
                        (map (fn [k] [k (levenshtein target (name k))]))
                        (filter (fn [[_ d]] (<= d 3)))
                        (sort-by (fn [[k d]] [d (name k)])))]
    (when-let [[best _] (first candidates)]
      (name best))))

(defn raw-defaults-yaml
  "Returns the raw UTF-8 text of `resources/nix-nspawnery/defaults.yaml`."
  []
  (if-let [res (io/resource defaults-resource)]
    (result/ok (slurp res :encoding "UTF-8"))
    (result/err :defaults/missing-resource
                (str "Missing shipped defaults resource: " defaults-resource))))

(defn load-defaults
  "Parses and validates `resources/nix-nspawnery/defaults.yaml`."
  []
  (result/let-ok [raw (raw-defaults-yaml)
                  parsed (yaml/parse-string raw)]
    (let [kw (walk/keywordize-keys parsed)]
      (if (m/validate config-schema kw)
        (result/ok kw)
        (result/err :defaults/invalid-shipped-defaults
                    (str "Shipped defaults failed schema validation: "
                         (pr-str (me/humanize (m/explain config-schema kw)))))))))

(defn- explain->errors
  [explanation]
  (let [with-msgs (me/with-error-messages explanation)]
    (mapv (fn [{:keys [path type message value] :as err}]
            (let [parent-path (vec (butlast path))
                  leaf-key (last path)
                  allowed (get allowed-keys-by-path parent-path)
                  hint (when (and (= :malli.core/extra-key type) (some? allowed) (keyword? leaf-key))
                         (closest-key leaf-key allowed))
                  full-msg (cond
                             (and (= :malli.core/extra-key type) hint)
                             (str "Unknown configuration key `" (name leaf-key) "` (did you mean `" hint "`?)")

                             (= :malli.core/extra-key type)
                             (str "Unknown configuration key `" (if (keyword? leaf-key) (name leaf-key) (str leaf-key)) "`")

                             :else
                             (str (or message (me/error-message err))
                                  (when (some? value) (str " (got " (pr-str value) ")"))))]
              (result/error :config/invalid full-msg (vec path))))
          (:errors with-msgs))))

(defn validate-config
  "Validates a merged configuration map against `config-schema`, returning a
  `citena.result` envelope with closest-key hints on unknown keys."
  [cfg]
  (if (m/validate config-schema cfg)
    (result/ok cfg)
    (result/errors (explain->errors (m/explain config-schema cfg)))))

(defn- merge-layer
  "Recursively merges maps while replacing vectors and scalars whole."
  [base override]
  (cond
    (nil? override) base
    (and (map? base) (map? override))
    (medley/deep-merge base override)
    :else override))

(defn- record-provenance
  [prov source-label override prefix]
  (if-not (map? override)
    prov
    (reduce-kv (fn [acc k v]
                 (let [path (conj prefix k)]
                   (if (map? v)
                     (record-provenance acc source-label v path)
                     (assoc acc path {:value v :source source-label}))))
               prov
               override)))

(defn- parse-int-env
  [env-k raw]
  (if-let [n (parse-long raw)]
    (result/ok n)
    (result/err :config/invalid
                (str "Environment variable `" env-k "` must be an integer (got " (pr-str raw) ")")
                [env-k])))

(defn- parse-bool-env
  [env-k raw]
  (case (string/lower-case raw)
    "true" (result/ok true)
    "false" (result/ok false)
    (result/err :config/invalid
                (str "Environment variable `" env-k "` must be `true` or `false` (got " (pr-str raw) ")")
                [env-k])))

(def ^:private env-mapping
  "Uniform `<APP>_<SECTION>_<KEY>` mapping from `NIX_NSPAWNERY_*` environment
  variables to config paths and typed coercers."
  {"NIX_NSPAWNERY_BACKEND" {:path [:backend] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_CATALOG_DIR" {:path [:catalog_dir] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_FORMAT" {:path [:format] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_NIX_FLAKE_REF" {:path [:nix :flake_ref] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_NIX_LINUX_SYSTEM" {:path [:nix :linux_system] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_NIX_CORES" {:path [:nix :cores] :parse parse-int-env}
   "NIX_NSPAWNERY_NIX_MAX_JOBS" {:path [:nix :max_jobs] :parse parse-int-env}
   "NIX_NSPAWNERY_BUILDER_NAME" {:path [:builder :name] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_BUILDER_HOST_NAME" {:path [:builder :host_name] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_BUILDER_SSH_USER" {:path [:builder :ssh_user] :parse (fn [_ s] (result/ok s))}
   "NIX_NSPAWNERY_BUILDER_PORT" {:path [:builder :port] :parse parse-int-env}
   "NIX_NSPAWNERY_BUILDER_SPEED_FACTOR" {:path [:builder :speed_factor] :parse parse-int-env}
   "NIX_NSPAWNERY_PROBE_TIMEOUT_SECONDS" {:path [:probe :timeout_seconds] :parse parse-int-env}
   "NIX_NSPAWNERY_PROBE_WAKE_STOPPED_VMS" {:path [:probe :wake_stopped_vms] :parse parse-bool-env}
   "NIX_NSPAWNERY_VERIFY_TIMEOUT_SECONDS" {:path [:verify :timeout_seconds] :parse parse-int-env}})

(defn env->override
  "Extracts typed sparse overrides from `env-map`, returning a `citena.result`."
  [env-map]
  (let [entries (keep (fn [[env-k {:keys [path parse]}]]
                        (let [raw (get env-map env-k)]
                          (when (and (string? raw) (not (string/blank? raw)))
                            (result/map-ok (parse env-k (string/trim raw))
                                           (fn [v] [path v])))))
                      env-mapping)]
    (result/map-ok (result/collect entries)
                   (fn [pairs]
                     (reduce (fn [acc [path v]] (assoc-in acc path v)) {} pairs)))))

(defn parse-user-yaml
  "Parses sparse user YAML configuration text into a keywordized map. Blank or
  empty YAML yields `{}`."
  [yaml-text]
  (if (or (nil? yaml-text) (string/blank? yaml-text))
    (result/ok {})
    (result/let-ok [parsed (yaml/parse-string yaml-text)]
      (cond
        (nil? parsed) (result/ok {})
        (map? parsed) (result/ok (walk/keywordize-keys parsed))
        :else (result/err :config/invalid
                          "User configuration YAML must be a mapping at top level"
                          [])))))

(defn resolve-config
  "Merges shipped defaults with optional sparse `:user` (map or YAML string),
  `:env` (map of env vars), and `:flags` (map) layers, validating the merged
  result and returning `{:config ... :provenance ...}` inside a `citena.result`."
  ([]
   (resolve-config {}))
  ([{:keys [user user-yaml env flags]}]
   (result/let-ok [defaults-map (load-defaults)
                   user-map (if (some? user-yaml)
                              (parse-user-yaml user-yaml)
                              (result/ok (if (map? user) (walk/keywordize-keys user) {})))
                   env-map (if (map? env) (env->override env) (result/ok {}))
                   :let [flag-map (if (map? flags) (walk/keywordize-keys flags) {})
                         layers [[:defaults defaults-map]
                                 [:user user-map]
                                 [:env env-map]
                                 [:flag flag-map]]
                         merged (reduce (fn [acc [_ layer]] (merge-layer acc layer)) {} layers)
                         provenance (reduce (fn [acc [src layer]]
                                              (record-provenance acc src layer []))
                                            {}
                                            layers)]
                   validated (validate-config merged)]
     (result/ok {:config validated
                 :provenance provenance}))))

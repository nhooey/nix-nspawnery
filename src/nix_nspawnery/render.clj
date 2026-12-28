(ns nix-nspawnery.render
  "Decision-free humble renderers projecting typed `nix-nspawnery.ir` data into
  canonical RFC 8785 JSON (`citena.hash/canonical-json`) or readable terminal
  trees."
  (:require
   [citena.hash :as chash]
   [clojure.string :as string]))

(defn render-json
  "Serializes any IR map to deterministic RFC 8785 canonical JSON with a
  trailing newline."
  [ir-map]
  (str (chash/canonical-json ir-map) "\n"))

(defn- format-capability-lines
  [caps]
  (mapcat (fn [{:keys [label satisfied summary missing warnings]}]
            (let [icon (if satisfied "[ok]" "[missing]")]
              (concat [(str "  " icon " " label ": " summary)]
                      (map #(str "      - missing: " %) missing)
                      (map #(str "      ! caveat: " %) warnings))))
          caps))

(defn- format-backend-lines
  [b]
  (concat
   [(str "  - " (:id b) " (" (:name b) ") [" (:recommendation b) "]")]
   [(str "      summary: " (:summary b))]
   (when-let [t (:empirical_timing b)]
     [(str "      timing: " t)])
   (when-let [r (:rejection_reason b)]
     [(str "      rejected: " r)])
   (map #(str "      caveat: " %) (:caveats b))
   (when (or (seq (:citation_ids b)) (seq (:witness_ids b)))
     [(str "      citena: citations=[" (string/join ", " (:citation_ids b)) "]"
           " witnesses=[" (string/join ", " (:witness_ids b)) "]")])))

(defn- render-observe-tree
  [{:keys [host ready prereqs_ready capabilities]}]
  (string/join
   "\n"
   (concat
    [(str "Host observation (" (:os host) "/" (:arch host) ", " (:config_manager host) ")")
     (str "Status: " (cond
                       ready "ready (all 4 capabilities satisfied)"
                       prereqs_ready "prerequisites ready (run `nix-nspawnery verify`)"
                       :else "action needed"))
     ""
     "Capabilities:"]
    (format-capability-lines capabilities)
    [""])))

(defn- render-plan-lines
  [{:keys [title backend files notes commands host_nspawn_caveats]}]
  (concat
   [(str "Declarative plan: " title)
    (str "Backend: " (:id backend) " (" (:name backend) ")")]
   (when-let [t (:empirical_timing backend)]
     [(str "Empirical baseline: " t)])
   (when (seq (:caveats backend))
     (concat ["Caveats:"]
             (map #(str "  - " %) (:caveats backend))))
   (when (seq notes)
     (concat ["Notes:"]
             (map #(str "  - " %) notes)))
   (when (or (seq (:citation_ids backend)) (seq (:witness_ids backend)))
     [(str "Citena keys: citations=[" (string/join ", " (:citation_ids backend)) "]"
           " witnesses=[" (string/join ", " (:witness_ids backend)) "]")])
   [""
    "Declarative changes (no host files modified):"]
   (mapcat (fn [{:keys [path action snippet]}]
             [(str "  File: " path)
              (str "  Action: " action)
              "  ---"
              (string/join "\n" (map #(str "  " %) (string/split-lines snippet)))
              "  ---"])
           files)
   (when (seq host_nspawn_caveats)
     (concat [""
              "Host systemd-nspawn constraints:"]
             (map (fn [{:keys [id summary witness_ids]}]
                    (str "  - " id ": " summary " [" (string/join ", " witness_ids) "]"))
                  host_nspawn_caveats)))
   [""
    "Apply and verify commands:"]
   (map #(str "  $ " %) commands)))

(defn- render-resolve-tree
  [{:keys [status host capabilities included_backends rejected_backends plan message]}]
  (string/join
   "\n"
   (concat
    [(str "Resolve (" (:os host) ", " (:config_manager host) "): " status)]
    (when message [message])
    [""
     "Capabilities:"]
    (format-capability-lines capabilities)
    (when plan
      (concat [""] (render-plan-lines plan)))
    (when (= "needs-preference" status)
      (concat
       [""
        "Included backends (ranked):"]
       (mapcat format-backend-lines included_backends)
       [""
        "Rejected backends (with rationale):"]
       (mapcat format-backend-lines rejected_backends)))
    [""])))

(defn- render-verify-tree
  [{:keys [passed flake_ref attr elapsed_seconds message failing_capabilities]}]
  (string/join
   "\n"
   (concat
    [(str "Verify (" flake_ref "#" attr "): " (if passed "PASSED" "FAILED"))]
    (when elapsed_seconds [(str "Elapsed: " elapsed_seconds "s")])
    (when message [(str "Detail: " message)])
    (when (seq failing_capabilities)
      (concat [""
               "Failing prerequisites:"]
              (format-capability-lines failing_capabilities)))
    [""])))

(defn- render-config-show-tree
  [{:keys [entries]}]
  (string/join
   "\n"
   (concat
    ["Effective configuration (key = value [source]):"]
    (map (fn [{:keys [key value source]}]
           (str "  " key " = " (pr-str value) " [" source "]"))
         entries)
    [""])))

(defn- render-error-tree
  [{:keys [errors]}]
  (string/join
   "\n"
   (concat
    (map (fn [{:keys [code message path]}]
           (str "error [" code "]"
                (when (seq path) (str " " (string/join "." path)))
                ": " message))
         errors)
    [""])))

(def ^:private kind->tree-renderer
  {"observe" render-observe-tree
   "resolve" render-resolve-tree
   "plan" (fn [ir] (str (string/join "\n" (render-plan-lines ir)) "\n"))
   "verify" render-verify-tree
   "config-show" render-config-show-tree
   "error" render-error-tree})

(defn render-tree
  "Projects a typed IR map into a readable terminal tree string."
  [ir-map]
  (if-let [f (get kind->tree-renderer (:kind ir-map))]
    (f ir-map)
    (render-json ir-map)))

(defn render
  "Dispatches rendering by format (`\"json\"` or `\"tree\"`)."
  [fmt ir-map]
  (if (= "json" fmt)
    (render-json ir-map)
    (render-tree ir-map)))

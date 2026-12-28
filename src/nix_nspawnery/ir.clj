(ns nix-nspawnery.ir
  "Pure typed presentation IR separating view-model construction, sorting,
  and formatting metadata from humble terminal and JSON renderers."
  (:require
   [clojure.string :as string]))

(defn- capability->ir
  [{:keys [id label satisfied? summary missing warnings]}]
  {:id (name id)
   :label label
   :status (if satisfied? "pass" "missing")
   :satisfied satisfied?
   :summary summary
   :missing (vec (or missing []))
   :warnings (vec (or warnings []))})

(defn- backend->ir
  [{:keys [id name disposition recommendation rank summary empirical_timing
           caveats rejection_reason citation_ids witness_ids plan_template
           host_os config_managers]}]
  {:id id
   :name name
   :disposition disposition
   :recommendation (or recommendation disposition)
   :rank rank
   :summary summary
   :empirical_timing empirical_timing
   :caveats (vec caveats)
   :rejection_reason rejection_reason
   :citation_ids (vec (sort citation_ids))
   :witness_ids (vec (sort witness_ids))
   :plan_template plan_template
   :host_os (vec host_os)
   :config_managers (vec config_managers)})

(defn observe-view
  "Builds the typed IR map for `nix-nspawnery observe`."
  [snapshot eval-res]
  (let [var-tmp-fs (get-in snapshot [:kernel :var-tmp-fs])]
    {:kind "observe"
     :exit_code 0
     :host (cond-> {:os (name (:os snapshot))
                    :arch (or (:arch snapshot) "unknown")
                    :config_manager (name (:config-manager snapshot))
                    :nix_flavor (name (or (:nix-flavor snapshot) :unknown))
                    :vm_runtimes (into (sorted-map)
                                       (map (fn [[k v]] [(name k) (if (keyword? v) (name v) v)]))
                                       (or (:vm-runtimes snapshot) {}))}
             (some? var-tmp-fs) (assoc :var_tmp_fs var-tmp-fs))
     :ready (:ready? eval-res)
     :prereqs_ready (:prereqs-ready? eval-res)
     :capabilities (mapv capability->ir (:capabilities eval-res))}))

(defn plan-view
  "Builds the typed IR map for `nix-nspawnery plan`."
  [plan]
  {:kind "plan"
   :exit_code 0
   :title (:title plan)
   :backend (backend->ir (:backend plan))
   :host_os (:host-os plan)
   :config_manager (:config-manager plan)
   :files (mapv (fn [{:keys [path action snippet]}]
                  {:path path :action action :snippet snippet})
                (:files plan))
   :notes (vec (or (:notes plan) []))
   :commands (vec (:commands plan))
   :host_nspawn_caveats (mapv (fn [{:keys [id summary witness_ids]}]
                                {:id id :summary summary :witness_ids (vec (sort witness_ids))})
                              (or (:host-nspawn-caveats plan) []))})

(defn resolve-view
  "Builds the typed IR map for `nix-nspawnery resolve`."
  [{:keys [status exit-code evaluation snapshot plan options message]}]
  (let [included (filterv #(= "included" (:disposition %)) options)
        rejected (filterv #(= "rejected" (:disposition %)) options)]
    (cond-> {:kind "resolve"
             :status (name status)
             :exit_code exit-code
             :host {:os (name (:os snapshot))
                    :config_manager (name (:config-manager snapshot))}
             :capabilities (mapv capability->ir (:capabilities evaluation))
             :included_backends (mapv backend->ir included)
             :rejected_backends (mapv backend->ir rejected)}
      (some? message) (assoc :message message)
      (some? plan) (assoc :plan (plan-view plan)))))

(defn verify-view
  "Builds the typed IR map for `nix-nspawnery verify`."
  [{:keys [passed? flake-ref attr elapsed-seconds message failing-capabilities]}]
  (cond-> {:kind "verify"
           :passed (boolean passed?)
           :exit_code (if passed? 0 1)
           :flake_ref flake-ref
           :attr attr
           :elapsed_seconds elapsed-seconds
           :message message}
    (seq failing-capabilities)
    (assoc :failing_capabilities (mapv capability->ir failing-capabilities))))

(defn config-show-view
  "Builds the typed IR map for `nix-nspawnery config show`."
  [{:keys [config provenance defaults-only?]}]
  {:kind "config-show"
   :exit_code 0
   :defaults_only (boolean defaults-only?)
   :config config
   :entries (->> provenance
                 (map (fn [[path {:keys [value source]}]]
                        {:key (string/join "." (map name path))
                         :value value
                         :source (name source)}))
                 (sort-by :key)
                 vec)})

(defn error-view
  "Builds the typed IR map for structured CLI errors."
  [exit-code errors]
  {:kind "error"
   :ok false
   :exit_code exit-code
   :errors (mapv (fn [{:keys [code message path]}]
                   (cond-> {:code (if (keyword? code)
                                    (if-let [ns-p (namespace code)]
                                      (str ns-p "/" (name code))
                                      (name code))
                                    (str code))
                            :message message}
                     (seq path) (assoc :path (mapv #(if (keyword? %) (name %) (str %)) path))))
                 errors)})

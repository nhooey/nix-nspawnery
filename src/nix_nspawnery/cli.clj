(ns nix-nspawnery.cli
  "Static AOT-safe CLI shell for `nix-nspawnery` built on `babashka/cli`.

  Zero `requiring-resolve` calls are used so GraalVM `native-image` closed-world
  analysis stays intact.

  Exit-code contract:
  - `0`: `observe`, `config show`, `ready`, `ready-to-verify`, single-path `resolve`/`plan`, or passing `verify`.
  - `1`: failed `verify` run or unsatisfied verification prerequisite.
  - `2`: CLI usage, config/schema validation, unknown/rejected backend, or I/O error.
  - `3`: `needs-preference` (multiple valid backends and no saved preference)."
  (:gen-class)
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [nix-nspawnery.catalog :as catalog]
   [nix-nspawnery.defaults :as defaults]
   [nix-nspawnery.ir :as ir]
   [nix-nspawnery.reconcile :as reconcile]
   [nix-nspawnery.render :as render]
   [nix-nspawnery.shell.probe :as probe]
   [nix-nspawnery.shell.verify :as verify])
  (:import
   (java.io IOException)))

(def ^:private version-resource "nix-nspawnery/VERSION")

(def ^:private cached-version
  (delay
    (if-let [u (io/resource version-resource)]
      (string/trim (slurp u :encoding "UTF-8"))
      "unknown")))

(defn app-version
  []
  @cached-version)

(def ^:private help-text
  (str "nix-nspawnery — declarative host-capability reconciler for sandboxed systemd-nspawn NixOS tests\n\n"
       "Usage:\n"
       "  nix-nspawnery <command> [options]\n\n"
       "Commands:\n"
       "  observe       Read-only host, Nix daemon, VM runtime, and capability probe\n"
       "  resolve       Evaluate capabilities and emit ready, plan, or needs-preference (exit 3)\n"
       "  plan          Emit exact declarative Nix module or config diffs without host mutation\n"
       "  verify        Run the opt-in 5-second container chaos smoke test\n"
       "  config show   Inspect shipped defaults (--defaults) or merged config with provenance\n\n"
       "Options:\n"
       "  --json              Emit canonical RFC 8785 JSON output\n"
       "  --tree              Emit readable terminal tree output (default)\n"
       "  --backend <id>      Select backend ID explicitly\n"
       "  --config <path>     Override $XDG_CONFIG_HOME/nix-nspawnery/config.yaml\n"
       "  --catalog <dir>     Override catalog directory path\n"
       "  --flake <ref>       Override flake reference for `verify`\n"
       "  --system <sys>      Override Linux system (`auto`, `aarch64-linux`, or `x86_64-linux`)\n"
       "  --defaults          With `config show`, print raw shipped defaults.yaml\n"
       "  -h, --help          Show this help text\n"
       "  -V, --version       Print version\n\n"
       "Exit codes:\n"
       "  0  ready / ready-to-verify / observe / config show / plan / passing verify\n"
       "  1  verify failed or prerequisites unmet\n"
       "  2  usage, schema, config, unknown/rejected backend, or I/O error\n"
       "  3  needs-preference (multiple valid backends and no saved preference)\n"))

(def ^:private shared-spec
  {:json {:coerce :boolean}
   :tree {:coerce :boolean}
   :backend {:coerce :string}
   :config {:coerce :string}
   :catalog {:coerce :string}
   :flake {:coerce :string}
   :system {:coerce :string}
   :defaults {:coerce :boolean}
   :help {:alias :h :coerce :boolean}
   :version {:alias :V :coerce :boolean}})

(defn- default-user-config-path
  [env]
  (let [xdg (get env "XDG_CONFIG_HOME")
        home (get env "HOME")]
    (cond
      (and xdg (not (string/blank? xdg))) (str xdg "/nix-nspawnery/config.yaml")
      (and home (not (string/blank? home))) (str home "/.config/nix-nspawnery/config.yaml")
      :else nil)))

(defn- read-user-config
  [opts env read-file-fn]
  (try
    (if-let [explicit (:config opts)]
      (if-let [content (read-file-fn explicit)]
        (result/ok content)
        (result/err :config/not-found (str "Configuration file not found: " explicit) [:config]))
      (let [xdg-path (default-user-config-path env)]
        (result/ok (when xdg-path (read-file-fn xdg-path)))))
    (catch IOException ex
      (result/err :config/io-error
                  (str "Failed to read configuration file: " (.getMessage ex))
                  [:config]))))

(defn- opts->flag-overrides
  [opts]
  (cond-> {}
    (:json opts) (assoc :format "json")
    (and (:tree opts) (not (:json opts))) (assoc :format "tree")
    (some? (:backend opts)) (assoc :backend (:backend opts))
    (some? (:catalog opts)) (assoc :catalog_dir (:catalog opts))
    (some? (:flake opts)) (assoc-in [:nix :flake_ref] (:flake opts))
    (some? (:system opts)) (assoc-in [:nix :linux_system] (:system opts))))

(defn- resolve-runtime-config
  [opts {:keys [env read-file-fn]}]
  (result/let-ok [user-yaml (read-user-config opts env read-file-fn)]
    (defaults/resolve-config {:user-yaml user-yaml
                              :env env
                              :flags (opts->flag-overrides opts)})))

(defn- load-runtime-catalog
  [cfg provenance adapters]
  (if-let [cat (:catalog adapters)]
    (result/ok cat)
    (let [allow-fallback? (= :defaults (get-in provenance [[:catalog_dir] :source] :defaults))]
      (catalog/load-catalog (:catalog_dir cfg) {:allow-bundled-fallback? allow-fallback?}))))

(defn- err-response
  [fmt exit-code errors]
  (let [view (ir/error-view exit-code errors)]
    (if (= "json" fmt)
      {:exit exit-code :out (render/render-json view) :err ""}
      {:exit exit-code :out "" :err (render/render-tree view)})))

(defn- early-format
  [opts env]
  (cond
    (:json opts) "json"
    (:tree opts) "tree"
    (= "json" (some-> (get env "NIX_NSPAWNERY_FORMAT") string/trim)) "json"
    :else "tree"))

(defn- check-help-version-or-args
  [{:keys [opts args]} adapters f]
  (let [fmt (early-format opts (:env adapters))]
    (cond
      (:help opts) {:exit 0 :out help-text :err ""}
      (:version opts) {:exit 0 :out (str "nix-nspawnery " (app-version) "\n") :err ""}
      (seq args) (err-response fmt 2
                               [(result/error :cli/unexpected-args
                                              (str "Unexpected positional arguments: " (string/join " " args)))])
      :else (f fmt))))

(defn- handle-observe
  [{:keys [opts] :as ctx} adapters]
  (check-help-version-or-args
   ctx adapters
   (fn [early-fmt]
     (let [cfg-res (resolve-runtime-config opts adapters)]
       (if (result/err? cfg-res)
         (err-response early-fmt 2 (:errors cfg-res))
         (let [{:keys [config]} (:value cfg-res)
               fmt (:format config)
               snap-res ((:probe-fn adapters) config)]
           (if (result/err? snap-res)
             (err-response fmt 2 (:errors snap-res))
             (let [snapshot (:value snap-res)
                   ev (reconcile/evaluate-capabilities snapshot)
                   view (ir/observe-view snapshot ev)]
               {:exit 0
                :out (render/render fmt view)
                :err ""}))))))))

(defn- handle-resolve
  [{:keys [opts] :as ctx} adapters]
  (check-help-version-or-args
   ctx adapters
   (fn [early-fmt]
     (let [cfg-res (resolve-runtime-config opts adapters)]
       (if (result/err? cfg-res)
         (err-response early-fmt 2 (:errors cfg-res))
         (let [{:keys [config provenance]} (:value cfg-res)
               fmt (:format config)
               res (result/let-ok [cat (load-runtime-catalog config provenance adapters)
                                   snapshot ((:probe-fn adapters) config)
                                   resolved (reconcile/resolve-host
                                             cat snapshot config
                                             {:provenance provenance
                                              :explicit-backend? (some? (:backend opts))})]
                     (let [view (ir/resolve-view resolved)]
                       (result/ok {:exit (:exit-code resolved)
                                   :out (render/render fmt view)
                                   :err ""})))]
           (if (result/ok? res)
             (:value res)
             (err-response fmt 2 (:errors res)))))))))

(defn- handle-plan
  [{:keys [opts] :as ctx} adapters]
  (check-help-version-or-args
   ctx adapters
   (fn [early-fmt]
     (let [cfg-res (resolve-runtime-config opts adapters)]
       (if (result/err? cfg-res)
         (err-response early-fmt 2 (:errors cfg-res))
         (let [{:keys [config provenance]} (:value cfg-res)
               fmt (:format config)
               res (result/let-ok [cat (load-runtime-catalog config provenance adapters)
                                   snapshot ((:probe-fn adapters) config)
                                   :let [chosen-id (or (:backend config)
                                                       (:id (reconcile/default-single-backend cat snapshot)))]]
                     (if chosen-id
                       (result/let-ok [plan (reconcile/build-plan cat snapshot config provenance chosen-id)]
                         (result/ok {:exit 0
                                     :out (render/render fmt (ir/plan-view plan))
                                     :err ""}))
                       (let [ev (reconcile/evaluate-capabilities snapshot)
                             needs-pref {:status :needs-preference
                                         :exit-code 3
                                         :evaluation ev
                                         :snapshot snapshot
                                         :options (catalog/backends-for-host cat (:os snapshot))
                                         :message "Pass `--backend <id>` to render a declarative plan for a specific backend."}]
                         (result/ok {:exit 3
                                     :out (render/render fmt (ir/resolve-view needs-pref))
                                     :err ""}))))]
           (if (result/ok? res)
             (:value res)
             (err-response fmt 2 (:errors res)))))))))

(defn- handle-verify
  [{:keys [opts] :as ctx} adapters]
  (check-help-version-or-args
   ctx adapters
   (fn [early-fmt]
     (let [cfg-res (resolve-runtime-config opts adapters)]
       (if (result/err? cfg-res)
         (err-response early-fmt 2 (:errors cfg-res))
         (let [{:keys [config]} (:value cfg-res)
               fmt (:format config)
               res (if (:custom-verify? adapters)
                     ((:verify-fn adapters) config)
                     (result/let-ok [snapshot ((:probe-fn adapters) config)]
                       ((:verify-fn adapters) config {:snapshot snapshot})))]
           (if (result/ok? res)
             (let [view (ir/verify-view (:value res))]
               {:exit (:exit_code view)
                :out (render/render fmt view)
                :err ""})
             (err-response fmt 2 (:errors res)))))))))

(defn- handle-config-show
  [{:keys [opts] :as ctx} adapters]
  (check-help-version-or-args
   ctx adapters
   (fn [early-fmt]
     (if (:defaults opts)
       (if (= "json" early-fmt)
         (let [res (defaults/resolve-config)]
           (if (result/ok? res)
             (let [view (ir/config-show-view (assoc (:value res) :defaults-only? true))]
               {:exit 0 :out (render/render-json view) :err ""})
             (err-response early-fmt 2 (:errors res))))
         (let [raw-res (defaults/raw-defaults-yaml)]
           (if (result/ok? raw-res)
             {:exit 0 :out (:value raw-res) :err ""}
             (err-response early-fmt 2 (:errors raw-res)))))
       (let [res (resolve-runtime-config opts adapters)]
         (if (result/ok? res)
           (let [{:keys [config provenance]} (:value res)
                 view (ir/config-show-view {:config config
                                            :provenance provenance
                                            :defaults-only? false})]
             {:exit 0 :out (render/render (:format config) view) :err ""})
           (err-response early-fmt 2 (:errors res))))))))

(defn- default-read-file
  [path]
  (when (and path (bfs/exists? path) (bfs/regular-file? path))
    (slurp path :encoding "UTF-8")))

(def ^:private command-table
  [{:cmds ["config" "show"] :handler handle-config-show}
   {:cmds ["observe"] :handler handle-observe}
   {:cmds ["resolve"] :handler handle-resolve}
   {:cmds ["plan"] :handler handle-plan}
   {:cmds ["verify"] :handler handle-verify}])

(defn- match-command
  [args]
  (let [args-v (vec args)]
    (some (fn [{:keys [cmds handler]}]
            (when (and (>= (count args-v) (count cmds))
                       (= cmds (subvec args-v 0 (count cmds))))
              {:handler handler
               :args (subvec args-v (count cmds))}))
          command-table)))

(defn- fallback-error-format
  [args-vec env]
  (if (or (some #{"--json"} args-vec)
          (= "json" (some-> (get env "NIX_NSPAWNERY_FORMAT") string/trim)))
    "json"
    "tree"))

(defn run-cli
  "Pure-injectable CLI entrypoint returning `{:exit int :out str :err str}`."
  ([args]
   (run-cli args {}))
  ([args {:keys [probe-fn verify-fn env read-file-fn catalog]}]
   (let [effective-env (or env (into {} (System/getenv)))
         adapters {:probe-fn (or probe-fn probe/observe-host)
                   :verify-fn (or verify-fn verify/run-smoke-test)
                   :custom-verify? (some? verify-fn)
                   :env effective-env
                   :read-file-fn (or read-file-fn default-read-file)
                   :catalog catalog}
         args-vec (vec args)]
     (cond
       (or (empty? args-vec) (= "help" (first args-vec)))
       {:exit 0 :out help-text :err ""}

       :else
       (try
         (let [{:keys [args opts]} (cli/parse-args args-vec {:spec shared-spec
                                                             :restrict (set (keys shared-spec))})
               matched (match-command args)]
           (cond
             matched
             ((:handler matched) {:opts opts :args (:args matched)} adapters)

             (:help opts)
             {:exit 0 :out help-text :err ""}

             (:version opts)
             {:exit 0 :out (str "nix-nspawnery " (app-version) "\n") :err ""}

             :else
             (err-response
              (early-format opts effective-env)
              2
              [(result/error :cli/unknown-command
                             (str "Unknown command `" (string/join " " args) "`; run `nix-nspawnery --help`"))])))
         (catch clojure.lang.ExceptionInfo ex
           (err-response (fallback-error-format args-vec effective-env)
                         2
                         [(result/error :cli/invalid-args (.getMessage ex))]))
         (catch IOException ex
           (err-response (fallback-error-format args-vec effective-env)
                         2
                         [(result/error :cli/io-error (.getMessage ex))])))))))

(defn -main
  [& args]
  (let [{:keys [exit out err]} (run-cli args)]
    (when (seq out)
      (print out)
      (flush))
    (when (seq err)
      (binding [*out* *err*]
        (print err)
        (flush)))
    (shutdown-agents)
    (System/exit exit)))

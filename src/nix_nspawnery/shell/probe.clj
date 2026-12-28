(ns nix-nspawnery.shell.probe
  "Thin, strictly read-only, non-waking host observation shell built on
  `citena.shell.proc` for bounded subprocess execution."
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.shell.proc :as cproc]
   [clojure.java.io :as io]
   [clojure.string :as string])
  (:import
   (java.io File IOException)
   (java.lang ProcessBuilder$Redirect)
   (java.net URI)
   (java.nio.charset StandardCharsets)
   (java.util.concurrent TimeUnit)
   (java.util.zip GZIPInputStream)))

(def ^:private drain-grace-ms 5000)
(def ^:private max-include-depth 8)

(defn- safe-read-text
  "Reads UTF-8 text from `path`, returning nil on missing or unreadable files."
  [path]
  (try
    (when (and path (bfs/exists? path) (bfs/regular-file? path))
      (slurp (str path) :encoding "UTF-8"))
    (catch IOException _ nil)
    (catch SecurityException _ nil)))

(defn- safe-read-gzip-text
  [path]
  (try
    (when (and path (bfs/exists? path))
      (with-open [gz (GZIPInputStream. (io/input-stream (str path)))]
        (slurp gz :encoding "UTF-8")))
    (catch Exception _ nil)))

(defn- safe-close
  [^java.io.Closeable c]
  (when c
    (try (.close c) (catch Exception _ nil))))

(defn- deref-drain-future
  [fut]
  (let [v (deref fut drain-grace-ms ::timeout)]
    (if (= ::timeout v)
      (do
        (future-cancel fut)
        {:bytes (byte-array 0) :exceeded? false :drain-timed-out? true})
      v)))

(defn run-bounded-cmd
  "Executes `argv` with `/dev/null` stdin, scrubbed environment, bounded
  stdout/stderr draining, bounded future derefs, and deterministic process-tree
  teardown via `citena.shell.proc`."
  [argv {:keys [timeout-seconds max-output-bytes extra-env]}]
  (result/let-ok [valid-argv (cproc/validate-argv argv)]
    (try
      (let [pb (ProcessBuilder. ^java.util.List valid-argv)
            env-map (.environment pb)
            scrubbed (merge (cproc/scrub-env cproc/default-env-allowlist) (or extra-env {}))
            dev-null (File. "/dev/null")]
        (.clear env-map)
        (doseq [[k v] scrubbed]
          (when (some? v)
            (.put env-map (str k) (str v))))
        (when (.exists dev-null)
          (.redirectInput pb (ProcessBuilder$Redirect/from dev-null)))
        (let [^Process proc (.start pb)
              _ (safe-close (.getOutputStream proc))
              exceeded? (atom false)
              timed-out? (atom false)
              on-exceed (fn []
                          (reset! exceeded? true)
                          (cproc/destroy-process-tree! proc))
              drain-safe (fn [stream]
                           (try
                             (cproc/read-bounded-drain stream max-output-bytes on-exceed)
                             (catch IOException _
                               {:bytes (byte-array 0) :exceeded? @exceeded?})))
              out-fut (future (drain-safe (.getInputStream proc)))
              err-fut (future (drain-safe (.getErrorStream proc)))]
          (try
            (let [finished? (.waitFor proc (long timeout-seconds) TimeUnit/SECONDS)]
              (when-not finished?
                (reset! timed-out? true)
                (cproc/destroy-process-tree! proc))
              (let [out-res (deref-drain-future out-fut)
                    err-res (deref-drain-future err-fut)
                    exit-code (if finished? (.exitValue proc) -1)]
                (result/ok {:exit exit-code
                            :timed-out? (boolean @timed-out?)
                            :exceeded? (boolean (or @exceeded?
                                                    (:exceeded? out-res)
                                                    (:exceeded? err-res)))
                            :stdout (String. ^bytes (:bytes out-res) StandardCharsets/UTF_8)
                            :stderr (String. ^bytes (:bytes err-res) StandardCharsets/UTF_8)})))
            (finally
              (cproc/destroy-and-cancel! proc [out-fut err-fut])
              (safe-close (.getInputStream proc))
              (safe-close (.getErrorStream proc))))))
      (catch Exception ex
        (result/err :probe/exec-failed
                    (str "Failed to execute " (first valid-argv) ": " (.getMessage ex)))))))

(defn parse-machine-uri
  "Parses a Nix builder store URI (e.g. `ssh-ng://user@host:32222?compress=true`
  or scheme-less `user@host`) via `java.net.URI`, returning `{:scheme :user :host :port}`."
  [raw-uri]
  (let [trimmed (string/trim (or raw-uri ""))
        with-scheme (if (re-find #"^[a-zA-Z][a-zA-Z0-9+.-]*://" trimmed)
                      trimmed
                      (str "ssh://" trimmed))]
    (try
      (let [u (URI. with-scheme)
            host (.getHost u)
            user (.getUserInfo u)
            port (.getPort u)]
        {:scheme (.getScheme u)
         :user (when-not (string/blank? user) user)
         :host (or host trimmed)
         :port (when (pos? port) port)})
      (catch Exception _
        {:scheme nil :user nil :host trimmed :port nil}))))

(defn- strip-comment
  [line]
  (let [idx (string/index-of line "#")]
    (string/trim (if idx (subs line 0 idx) line))))

(defn parse-machines-text
  "Structured parser for Nix machine declarations (line- or semicolon-delimited,
  stripping `#` comments and recursively expanding `@file` includes with cycle
  and depth guards)."
  ([text]
   (parse-machines-text text {:read-file-fn (constantly nil)}))
  ([text {:keys [read-file-fn depth visited]
          :or {read-file-fn (constantly nil)
               depth 0
               visited #{}}}]
   (if (> depth max-include-depth)
     []
     (let [entries (->> (string/split (or text "") #"[\r\n;]+")
                        (map strip-comment)
                        (remove string/blank?))]
       (vec
        (mapcat
         (fn [line]
           (if (string/starts-with? line "@")
             (let [inc-path (string/trim (subs line 1))]
               (if (or (string/blank? inc-path) (contains? visited inc-path))
                 []
                 (if-let [inc-text (read-file-fn inc-path)]
                   (parse-machines-text inc-text
                                        {:read-file-fn read-file-fn
                                         :depth (inc depth)
                                         :visited (conj visited inc-path)})
                   [])))
             (let [cols (string/split line #"\s+")
                   uri (first cols)]
               (when (seq uri)
                 (let [{:keys [user host port]} (parse-machine-uri uri)
                       split-csv (fn [s]
                                   (if (or (nil? s) (string/blank? s) (= "-" s))
                                     []
                                     (vec (remove string/blank? (string/split s #",")))))]
                   [{:uri uri
                     :user user
                     :host host
                     :port port
                     :systems (split-csv (nth cols 1 nil))
                     :ssh-key (let [k (nth cols 2 nil)] (when (and k (not= "-" k)) k))
                     :max-jobs (some-> (nth cols 3 nil) parse-long)
                     :speed-factor (some-> (nth cols 4 nil) parse-long)
                     :supported-features (split-csv (nth cols 5 nil))
                     :mandatory-features (split-csv (nth cols 6 nil))}])))))
         entries))))))

(defn parse-orbstack-ssh-aliases
  "Parses OpenSSH config text and returns the set of `Host` aliases targeting
  OrbStack's loopback endpoint (`HostName 127.0.0.1` + `Port 32222`)."
  [ssh-config-text]
  (let [lines (string/split-lines (or ssh-config-text ""))
        flush-block (fn [acc {:keys [hosts hostname port]}]
                      (if (and (= "127.0.0.1" hostname) (= 32222 port))
                        (into acc hosts)
                        acc))]
    (loop [remaining lines
           current {:hosts [] :hostname nil :port nil}
           acc #{}]
      (if-let [raw (first remaining)]
        (let [line (strip-comment raw)]
          (if (string/blank? line)
            (recur (rest remaining) current acc)
            (let [[k & vs] (string/split line #"\s+")
                  kl (string/lower-case k)
                  v (first vs)]
              (case kl
                "host" (recur (rest remaining)
                              {:hosts (vec vs) :hostname nil :port nil}
                              (flush-block acc current))
                "hostname" (recur (rest remaining)
                                  (assoc current :hostname v)
                                  acc)
                "port" (recur (rest remaining)
                              (assoc current :port (some-> v parse-long))
                              acc)
                (recur (rest remaining) current acc)))))
        (flush-block acc current)))))

(defn- read-system-orbstack-ssh-aliases
  []
  (let [dir (bfs/path "/etc/ssh/ssh_config.d")]
    (if (and (bfs/exists? dir) (bfs/directory? dir))
      (try
        (reduce (fn [acc p]
                  (if (bfs/regular-file? p)
                    (into acc (parse-orbstack-ssh-aliases (safe-read-text p)))
                    acc))
                #{}
                (bfs/glob dir "*.conf"))
        (catch Exception _ #{}))
      #{})))

(defn parse-nix-config-json
  "Extracts normalized Nix daemon settings from `nix config show --json` output."
  [json-text]
  (try
    (let [raw (json/parse-string json-text true)
          val-of (fn [k] (get-in raw [k :value]))]
      (result/ok
       {:experimental-features (vec (or (val-of :experimental-features) []))
        :auto-allocate-uids (boolean (val-of :auto-allocate-uids))
        :use-cgroups (boolean (val-of :use-cgroups))
        :system-features (vec (or (val-of :system-features) []))
        :sandbox-paths (vec (distinct (concat (or (val-of :extra-sandbox-paths) [])
                                              (or (val-of :sandbox-paths) []))))
        :builders (val-of :builders)
        :builders-use-substitutes (boolean (val-of :builders-use-substitutes))}))
    (catch Exception ex
      (result/err :probe/invalid-nix-config-json
                  (str "Failed to parse `nix config show --json`: " (.getMessage ex))))))

(defn parse-orbctl-list-json
  "Parses `orbctl list --format json` output into `{vm-name -> :running|:stopped}`
  or nil when malformed."
  [json-text]
  (try
    (let [items (json/parse-string json-text true)]
      (when (sequential? items)
        (into {}
              (keep (fn [m]
                      (when-let [n (:name m)]
                        [n (if (= "running" (some-> (:state m) string/lower-case))
                             :running
                             :stopped)])))
              items)))
    (catch Exception _ nil)))

(defn parse-store-info-json
  "Parses `nix store info --store <uri> --json` output for trust and version."
  [json-text]
  (try
    (let [raw (json/parse-string json-text true)
          trusted (:trusted raw)]
      {:trusted? (or (= 1 trusted) (true? trusted))
       :version (:version raw)})
    (catch Exception _
      {:trusted? false :version nil})))

(defn- detect-os
  []
  (let [os-name (string/lower-case (or (System/getProperty "os.name") ""))]
    (cond
      (string/includes? os-name "mac") :darwin
      (string/includes? os-name "darwin") :darwin
      :else :linux)))

(defn- detect-arch
  [os]
  (let [raw (string/lower-case (or (System/getProperty "os.arch") ""))
        cpu (cond
              (or (= "aarch64" raw) (= "arm64" raw)) "aarch64"
              (or (= "amd64" raw) (= "x86_64" raw)) "x86_64"
              :else raw)]
    (str cpu "-" (name os))))

(defn- detect-config-manager
  [os]
  (if (= :linux os)
    (if (bfs/exists? "/etc/NIXOS") :nixos :non-nixos-linux)
    (cond
      (or (bfs/exists? "/run/current-system/darwin-version")
          (bfs/exists? "/etc/static/darwin-version"))
      :nix-darwin

      (or (bfs/exists? "/nix/determinate-nixd")
          (bfs/exists? "/etc/nix/nix.custom.conf"))
      :vanilla-macos-determinate

      :else
      :vanilla-macos-upstream)))

(defn classify-orbctl-status
  "Classifies `orbctl status` exit code and stdout cleanly into
  `:running`, `:stopped`, `:starting`, or `:unknown`."
  [{:keys [exit timed-out? stdout]}]
  (let [out (string/lower-case (string/trim (or stdout "")))]
    (cond
      timed-out? :unknown
      (string/includes? out "stopped") :stopped
      (string/includes? out "starting") :starting
      (= 0 exit) :running
      (= 1 exit) :stopped
      (= 2 exit) :starting
      :else :unknown)))

(defn- probe-orbctl
  [cmd-opts]
  (if-not (bfs/which "orbctl")
    {:status :unavailable :vms nil}
    (let [st-res (run-bounded-cmd ["orbctl" "status"] cmd-opts)]
      (if (result/err? st-res)
        {:status :unknown :vms nil}
        (let [st (classify-orbctl-status (:value st-res))]
          (if (= :running st)
            (let [list-res (run-bounded-cmd ["orbctl" "list" "--format" "json"] cmd-opts)
                  vms (when (and (result/ok? list-res)
                                 (not (:timed-out? (:value list-res)))
                                 (zero? (:exit (:value list-res))))
                        (parse-orbctl-list-json (:stdout (:value list-res))))]
              (if (some? vms)
                {:status :running :vms vms}
                {:status :unknown :vms nil}))
            {:status st :vms nil}))))))

(defn- probe-vm-runtimes
  [cmd-opts]
  (let [orb (probe-orbctl cmd-opts)
        other-bins [:limactl :colima :utmctl :docker :podman]
        others (into {}
                     (map (fn [k] [k (if (bfs/which (name k)) :installed :absent)]))
                     other-bins)]
    {:runtimes (assoc others :orbctl (:status orb))
     :orbstack orb}))

(defn orbstack-target?
  "Returns true when `machine` targets an OrbStack VM (by known VM name on
  `:host` or `:user`, loopback port `32222`, `/etc/ssh/ssh_config.d` loopback
  alias, `.orbstack` SSH key path, or `orb` host naming)."
  [orbstack ssh-aliases machine]
  (let [vms (or (:vms orbstack) {})
        host (:host machine)
        user (:user machine)
        host-lc (string/lower-case (or host ""))]
    (boolean
     (or (contains? vms host)
         (and user (contains? vms user))
         (contains? ssh-aliases host)
         (and (= "127.0.0.1" host) (= 32222 (:port machine)))
         (= "orb" host-lc)
         (string/includes? host-lc "orb")
         (and (string? (:ssh-key machine))
              (string/includes? (:ssh-key machine) ".orbstack"))))))

(defn orbstack-guard-status
  "Non-waking guard for remote builder probing. Returns nil when SSH probing is
  safe, `:vm-stopped` when the target OrbStack VM is stopped or OrbStack itself
  is stopped/starting, or `:orbstack-unknown` when `orbctl` state is inconclusive
  (failing closed so `observe` never wakes a stopped VM)."
  [orbstack ssh-aliases machine]
  (let [orb-status (:status orbstack)
        vms (:vms orbstack)
        host (:host machine)
        user (:user machine)]
    (when (orbstack-target? orbstack ssh-aliases machine)
      (case orb-status
        :unavailable nil
        :stopped :vm-stopped
        :starting :vm-stopped
        :unknown :orbstack-unknown
        :running
        (cond
          (nil? vms) :orbstack-unknown
          (= :stopped (get vms host)) :vm-stopped
          (and user (= :stopped (get vms user))) :vm-stopped
          (or (= :running (get vms host))
              (and user (= :running (get vms user)))) nil
          :else :vm-stopped)
        :orbstack-unknown))))

(defn probe-remote-builders
  "Probes configured Linux remote builders using `cmd-runner`, skipping any
  stopped or inconclusive OrbStack VM unless `wake_stopped_vms` is true."
  [machines orbstack {:keys [probe-cfg ssh-aliases cmd-runner]
                      :or {ssh-aliases #{}
                           cmd-runner run-bounded-cmd}}]
  (let [cmd-opts {:timeout-seconds (:timeout_seconds probe-cfg)
                  :max-output-bytes (:max_output_bytes probe-cfg)
                  :extra-env {"NIX_SSHOPTS" (str "-o BatchMode=yes -o ConnectTimeout="
                                                 (:ssh_connect_timeout_seconds probe-cfg))}}
        wake? (true? (:wake_stopped_vms probe-cfg))]
    (mapv (fn [m]
            (if-let [guard-st (when-not wake?
                                (orbstack-guard-status orbstack ssh-aliases m))]
              {:uri (:uri m)
               :host (:host m)
               :status guard-st
               :trusted? false}
              (let [res (cmd-runner ["nix" "store" "info" "--store" (:uri m) "--json"] cmd-opts)]
                (if (and (result/ok? res)
                         (not (:timed-out? (:value res)))
                         (zero? (:exit (:value res))))
                  (let [info (parse-store-info-json (:stdout (:value res)))]
                    {:uri (:uri m)
                     :host (:host m)
                     :status :reachable
                     :trusted? (:trusted? info)
                     :version (:version info)})
                  {:uri (:uri m)
                   :host (:host m)
                   :status :unreachable
                   :trusted? false}))))
          machines)))

(defn linux-kernel-module-present?
  "Checks whether kernel module `mod-name` (relative `.ko` path `rel-ko` and
  optional kernel Kconfig symbol `kconfig-key`) is loaded, loadable (NixOS or
  FHS module trees), or compiled built-in (`modules.builtin` / `/proc/config.gz`)."
  [{:keys [proc-modules modules-builtin proc-config module-paths]} mod-name rel-ko kconfig-key]
  (let [mod-alt (string/replace mod-name "_" "-")
        loaded-re (re-pattern (str "(?m)^(?:" mod-name "|" mod-alt ")\\s"))
        builtin-re (re-pattern (str "(?m)(?:^|/)" (java.util.regex.Pattern/quote rel-ko) "$"))
        kcfg-re (when kconfig-key
                  (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote kconfig-key) "=[ym]$")))]
    (boolean
     (or (and proc-modules (re-find loaded-re proc-modules))
         (and modules-builtin (re-find builtin-re modules-builtin))
         (and kcfg-re proc-config (re-find kcfg-re proc-config))
         (some (fn [root]
                 (or (bfs/exists? (str root "/kernel/" rel-ko))
                     (bfs/exists? (str root "/kernel/" rel-ko ".xz"))
                     (bfs/exists? (str root "/kernel/" rel-ko ".zst"))))
               module-paths)))))

(defn- probe-linux-kernel
  [cmd-opts]
  (let [stat-fs (fn [path]
                  (let [r (run-bounded-cmd ["stat" "-fc" "%T" path] cmd-opts)]
                    (if (and (result/ok? r) (zero? (:exit (:value r))))
                      (string/trim (:stdout (:value r)))
                      "unknown")))
        cgroup-fs (stat-fs "/sys/fs/cgroup")
        var-tmp-fs (stat-fs "/var/tmp")
        controllers (if-let [txt (safe-read-text "/sys/fs/cgroup/cgroup.controllers")]
                      (vec (remove string/blank? (string/split (string/trim txt) #"\s+")))
                      [])
        release (let [r (run-bounded-cmd ["uname" "-r"] cmd-opts)]
                  (when (and (result/ok? r) (zero? (:exit (:value r))))
                    (string/trim (:stdout (:value r)))))
        module-roots (when release
                       (filterv bfs/exists?
                                [(str "/run/booted-system/kernel-modules/lib/modules/" release)
                                 (str "/lib/modules/" release)]))
        modules-builtin (some #(safe-read-text (str % "/modules.builtin")) module-roots)
        ctx {:proc-modules (safe-read-text "/proc/modules")
             :modules-builtin modules-builtin
             :proc-config (safe-read-gzip-text "/proc/config.gz")
             :module-paths module-roots}
        bridge-nf (when-let [v (safe-read-text "/proc/sys/net/bridge/bridge-nf-call-iptables")]
                    (= "1" (string/trim v)))]
    {:systemd-nspawn? (boolean (bfs/which "systemd-nspawn"))
     :cgroup-fs cgroup-fs
     :cgroup-controllers controllers
     :var-tmp-fs var-tmp-fs
     :nftables? (or (boolean (bfs/which "nft"))
                    (linux-kernel-module-present? ctx "nf_tables" "net/netfilter/nf_tables.ko" "CONFIG_NF_TABLES"))
     :sch-netem? (linux-kernel-module-present? ctx "sch_netem" "net/sched/sch_netem.ko" "CONFIG_NET_SCH_NETEM")
     :dev-net-tun? (bfs/exists? "/dev/net/tun")
     :dev-kvm? (bfs/exists? "/dev/kvm")
     :bridge-nf-call-iptables? (boolean bridge-nf)}))

(defn- resolve-configured-machines
  [nix-cfg]
  (let [builders-str (:builders nix-cfg)
        parse-opts {:read-file-fn safe-read-text}]
    (cond
      (and (string? builders-str) (not (string/blank? builders-str)))
      (parse-machines-text builders-str parse-opts)

      (some? (safe-read-text "/etc/nix/machines"))
      (parse-machines-text (safe-read-text "/etc/nix/machines") parse-opts)

      :else [])))

(defn observe-host
  "Performs a strictly read-only, non-waking host observation snapshot using
  the configured `:probe` settings from `cfg`."
  [cfg]
  (let [probe-cfg (:probe cfg)
        cmd-opts {:timeout-seconds (:timeout_seconds probe-cfg)
                  :max-output-bytes (:max_output_bytes probe-cfg)}
        os (detect-os)
        arch (detect-arch os)
        cm (detect-config-manager os)
        has-nix? (boolean (bfs/which "nix"))
        nix-res (when has-nix?
                  (run-bounded-cmd ["nix" "config" "show" "--json"] cmd-opts))
        nix-cfg (if (and nix-res (result/ok? nix-res) (zero? (:exit (:value nix-res))))
                  (let [parsed (parse-nix-config-json (:stdout (:value nix-res)))]
                    (if (result/ok? parsed) (:value parsed) {}))
                  {})
        daemon-ok? (if (and has-nix? (= :linux os))
                     (let [si (run-bounded-cmd ["nix" "store" "info" "--json"] cmd-opts)]
                       (boolean (and (result/ok? si) (not (:timed-out? (:value si))) (zero? (:exit (:value si))))))
                     (boolean (and nix-res (result/ok? nix-res) (zero? (:exit (:value nix-res))))))
        machines (resolve-configured-machines nix-cfg)
        {:keys [runtimes orbstack]} (probe-vm-runtimes cmd-opts)
        ssh-aliases (if (= :darwin os) (read-system-orbstack-ssh-aliases) #{})
        builder-probes (if (= :darwin os)
                         (probe-remote-builders machines orbstack {:probe-cfg probe-cfg
                                                                   :ssh-aliases ssh-aliases})
                         [])
        kernel (when (= :linux os) (probe-linux-kernel cmd-opts))]
    (result/ok {:os os
                :arch arch
                :config-manager cm
                :nix-flavor cm
                :nix-daemon-reachable? daemon-ok?
                :nix-config nix-cfg
                :machines machines
                :builder-probes builder-probes
                :vm-runtimes runtimes
                :kernel kernel
                :smoke-test {:status :not-run}})))

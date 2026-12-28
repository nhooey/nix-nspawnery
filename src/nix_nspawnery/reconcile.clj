(ns nix-nspawnery.reconcile
  "Pure host-capability evaluation, backend preference resolution, and
  declarative plan generation across Linux and macOS host archetypes."
  (:require
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [nix-nspawnery.catalog :as catalog]
   [nix-nspawnery.defaults :as defaults]))

(def required-experimental-features
  #{"nix-command" "flakes" "auto-allocate-uids" "cgroups"})

(def required-builder-features
  #{"nixos-test" "uid-range"})

(def required-cgroup-controllers
  #{"cpuset" "cpu" "io" "memory" "pids"})

(def exit-codes
  {:ok 0
   :verify-failed 1
   :error 2
   :needs-preference 3})

(defn- normalize-str-set
  [coll]
  (into #{} (keep #(when (some? %) (if (keyword? %) (name %) (str %)))) coll))

(defn matching-linux-builders
  "Returns `/etc/nix/machines` entries that build a Linux target and advertise
  both `nixos-test` and `uid-range`."
  [snapshot]
  (let [machines (or (:machines snapshot) [])]
    (filterv (fn [m]
               (let [sys (normalize-str-set (:systems m))
                     feats (normalize-str-set (:supported-features m))]
                 (and (or (contains? sys "aarch64-linux")
                          (contains? sys "x86_64-linux"))
                      (every? #(contains? feats %) required-builder-features))))
             machines)))

(defn- eligible-builder-probes
  "Joins `builder-probes` strictly against `matching-linux-builders` by `:uri`
  so an unrelated reachable machine cannot mask an unreachable container builder."
  [snapshot]
  (let [eligible (matching-linux-builders snapshot)
        eligible-uris (into #{} (map :uri) eligible)
        probes (or (:builder-probes snapshot) [])]
    {:eligible eligible
     :probes (filterv #(contains? eligible-uris (:uri %)) probes)}))

(defn- reachable-trusted-builder?
  [builder-probe]
  (and (= :reachable (:status builder-probe))
       (true? (:trusted? builder-probe))))

(defn resolve-linux-system
  "Resolves configured `nix.linux_system` (`\"auto\"`, `\"aarch64-linux\"`, or
  `\"x86_64-linux\"`) against `snapshot` so `x86_64-linux` hosts and builders
  work without manual overrides."
  [cfg snapshot]
  (let [configured (get-in cfg [:nix :linux_system])]
    (if (and configured (not= "auto" configured))
      configured
      (if (= :linux (:os snapshot))
        (if (contains? #{"aarch64-linux" "x86_64-linux"} (:arch snapshot))
          (:arch snapshot)
          "aarch64-linux")
        (let [{:keys [eligible probes]} (eligible-builder-probes snapshot)
              trusted-uris (into #{} (comp (filter reachable-trusted-builder?) (map :uri)) probes)
              preferred-machine (or (first (filter #(contains? trusted-uris (:uri %)) eligible))
                                    (first eligible))
              linux-sys (some #(#{"aarch64-linux" "x86_64-linux"} %) (:systems preferred-machine))]
          (or linux-sys "aarch64-linux"))))))

(defn- evaluate-kernel-capability
  [snapshot]
  (let [os (:os snapshot)]
    (if (= :linux os)
      (let [k (:kernel snapshot)
            cgroup2? (= "cgroup2fs" (:cgroup-fs k))
            controllers (normalize-str-set (:cgroup-controllers k))
            missing-ctrl (vec (sort (remove controllers required-cgroup-controllers)))
            nspawn? (boolean (:systemd-nspawn? k))
            netem? (boolean (:sch-netem? k))
            nft? (boolean (:nftables? k))
            tun? (boolean (:dev-net-tun? k))
            var-tmp-fs (:var-tmp-fs k)
            missing (cond-> []
                      (not nspawn?) (conj "systemd-nspawn")
                      (not cgroup2?) (conj "cgroup2fs")
                      (seq missing-ctrl) (conj (str "cgroup controllers: " (string/join ", " missing-ctrl)))
                      (not nft?) (conj "nftables")
                      (not netem?) (conj "sch_netem"))
            warnings (cond-> []
                       (not tun?) (conj "/dev/net/tun absent (required for devnet/TUN workloads)")
                       (true? (:bridge-nf-call-iptables? k))
                       (conj "CONFIG_BRIDGE_NETFILTER=y active; host bridge isolation needs extraForwardRules")
                       (and (some? var-tmp-fs) (not= "btrfs" var-tmp-fs))
                       (conj (str "/var/tmp uses `" var-tmp-fs "` (host-level `systemd-nspawn --ephemeral` reflinks require btrfs)")))]
        {:id :linux-container-kernel
         :label "Linux container kernel"
         :satisfied? (empty? missing)
         :summary (if (empty? missing)
                    "Local Linux kernel supports systemd-nspawn, cgroups v2, nftables, and tc netem."
                    (str "Missing local Linux kernel prerequisites: " (string/join "; " missing)))
         :missing missing
         :warnings warnings})
      (let [{:keys [probes]} (eligible-builder-probes snapshot)
            ready-builders (filterv reachable-trusted-builder? probes)
            stopped-vms (filterv #(= :vm-stopped (:status %)) probes)
            unknown-vms (filterv #(= :orbstack-unknown (:status %)) probes)]
        {:id :linux-container-kernel
         :label "Linux container kernel"
         :satisfied? (boolean (seq ready-builders))
         :summary (cond
                    (seq ready-builders)
                    (str "Reachable trusted Linux container builder available ("
                         (string/join ", " (map :uri ready-builders)) ").")
                    (seq stopped-vms)
                    (str "Configured Linux builder VM is currently stopped (not woken): "
                         (string/join ", " (map :host stopped-vms)) ".")
                    (seq unknown-vms)
                    (str "OrbStack VM state inconclusive (skipped SSH to stay non-waking): "
                         (string/join ", " (map :host unknown-vms)) ".")
                    :else
                    "No reachable trusted Linux builder exposing systemd-nspawn container kernel primitives.")
         :missing (if (seq ready-builders) [] ["reachable trusted Linux builder VM or host"])
         :warnings (cond-> []
                     (seq stopped-vms)
                     (conj "Stopped OrbStack VM was skipped to keep `observe` non-waking.")
                     (seq unknown-vms)
                     (conj "OrbStack status/list was inconclusive; skipped SSH probe to avoid waking stopped VMs."))}))))

(defn- evaluate-nix-daemon-capability
  [snapshot]
  (let [os (:os snapshot)
        nix-cfg (or (:nix-config snapshot) {})
        exp (normalize-str-set (:experimental-features nix-cfg))
        sys-feats (normalize-str-set (:system-features nix-cfg))
        sandbox-paths (normalize-str-set (:sandbox-paths nix-cfg))]
    (if (= :linux os)
      (let [missing (cond-> []
                      (not (every? #(contains? exp %) required-experimental-features))
                      (conj (str "experimental-features missing: "
                                 (string/join ", " (sort (remove exp required-experimental-features)))))
                      (not (true? (:auto-allocate-uids nix-cfg)))
                      (conj "auto-allocate-uids = true")
                      (not (true? (:use-cgroups nix-cfg)))
                      (conj "use-cgroups = true")
                      (not (contains? sys-feats "uid-range"))
                      (conj "system-features missing uid-range")
                      (not (contains? sys-feats "devnet"))
                      (conj "system-features missing devnet")
                      (not (contains? sandbox-paths "/dev/net"))
                      (conj "extra-sandbox-paths missing /dev/net"))
            warnings (cond-> []
                       (and (contains? sys-feats "kvm") (false? (:dev-kvm? (:kernel snapshot))))
                       (conj "nix.settings.system-features advertises `kvm` but /dev/kvm is absent; strip `kvm` with lib.mkForce"))]
        {:id :nix-daemon-sandbox-features
         :label "Nix daemon sandbox features"
         :satisfied? (empty? missing)
         :summary (if (empty? missing)
                    "Local Linux nix-daemon enables auto-allocate-uids, cgroups, uid-range, devnet, and /dev/net."
                    (str "Local nix-daemon missing sandbox features: " (string/join "; " missing)))
         :missing missing
         :warnings warnings})
      (let [eligible (matching-linux-builders snapshot)
            has-devnet? (some #(contains? (normalize-str-set (:supported-features %)) "devnet") eligible)
            substitutes? (true? (:builders-use-substitutes nix-cfg))
            missing (cond-> []
                      (empty? eligible)
                      (conj "/etc/nix/machines entry with linux system and nixos-test + uid-range features"))
            warnings (cond-> []
                       (and (seq eligible) (not has-devnet?))
                       (conj "Configured builder omits `devnet` feature (required for hybrid VM+container or /dev/net runs)")
                       (not substitutes?)
                       (conj "builders-use-substitutes is false; enable it so the builder pulls binary cache closures directly"))]
        {:id :nix-daemon-sandbox-features
         :label "Nix daemon sandbox features"
         :satisfied? (empty? missing)
         :summary (if (empty? missing)
                    "Remote builder advertises required container test features (`nixos-test`, `uid-range`)."
                    "No `/etc/nix/machines` entry advertises Linux `nixos-test` and `uid-range` features.")
         :missing missing
         :warnings warnings}))))

(defn- evaluate-build-path-capability
  [snapshot]
  (let [os (:os snapshot)]
    (if (= :linux os)
      (let [daemon-ok? (boolean (:nix-daemon-reachable? snapshot))]
        {:id :non-interactive-build-path
         :label "Non-interactive build path"
         :satisfied? daemon-ok?
         :summary (if daemon-ok?
                    "Local Linux Nix daemon is reachable non-interactively."
                    "Local Linux Nix daemon is not reachable.")
         :missing (if daemon-ok? [] ["reachable local nix-daemon"])
         :warnings []})
      (let [{:keys [eligible probes]} (eligible-builder-probes snapshot)
            trusted (filterv reachable-trusted-builder? probes)
            untrusted (filterv #(and (= :reachable (:status %)) (not (:trusted? %))) probes)
            stopped (filterv #(= :vm-stopped (:status %)) probes)
            unknown (filterv #(= :orbstack-unknown (:status %)) probes)
            missing (cond-> []
                      (empty? eligible) (conj "/etc/nix/machines entry for Linux builder")
                      (and (seq eligible) (empty? trusted))
                      (conj (cond
                              (seq stopped) "running Linux builder VM (currently stopped)"
                              (seq unknown) "determinable OrbStack VM state (`orbctl status` / `orbctl list`)"
                              :else "passwordless BatchMode=yes SSH + trusted-users on eligible Linux builder")))]
        {:id :non-interactive-build-path
         :label "Non-interactive build path"
         :satisfied? (boolean (and (seq eligible) (seq trusted)))
         :summary (cond
                    (and (seq eligible) (seq trusted))
                    (str "Non-interactive `ssh-ng` builder verified trusted ("
                         (string/join ", " (map :uri trusted)) ").")
                    (seq untrusted)
                    "Eligible remote builder is reachable via SSH, but SSH user is not in builder `trusted-users`."
                    (seq stopped)
                    "Eligible remote builder is configured, but its OrbStack VM is stopped (start it with `orbctl start`)."
                    (seq unknown)
                    "Eligible remote builder was skipped because OrbStack state was inconclusive."
                    :else
                    "No verified non-interactive Linux remote builder in `/etc/nix/machines`.")
         :missing missing
         :warnings (if (seq untrusted)
                     ["Add the SSH user to `nix.settings.trusted-users` on the Linux builder."]
                     [])}))))

(defn- evaluate-proof-of-life
  [snapshot]
  (let [smoke (:smoke-test snapshot)
        passed? (= :passed (:status smoke))]
    {:id :proof-of-life
     :label "Proof of life"
     :satisfied? passed?
     :summary (case (:status smoke)
                :passed (str "Opt-in `nspawn-chaos-smoke` passed"
                             (when-let [s (:elapsed-seconds smoke)] (str " in " s "s"))
                             ".")
                :failed (str "Opt-in `nspawn-chaos-smoke` failed: " (or (:message smoke) "unknown error"))
                "Not yet run in this observation; run `nix-nspawnery verify` to execute the 5s chaos smoke check.")
     :missing (if passed? [] ["passing `nix-nspawnery verify` run"])
     :warnings []}))

(defn evaluate-capabilities
  "Evaluates all four host-agnostic capability predicates purely from `snapshot`."
  [snapshot]
  (let [caps [(evaluate-kernel-capability snapshot)
              (evaluate-nix-daemon-capability snapshot)
              (evaluate-build-path-capability snapshot)
              (evaluate-proof-of-life snapshot)]
        prereqs-ready? (every? :satisfied? (take 3 caps))
        all-ready? (every? :satisfied? caps)]
    {:capabilities caps
     :prereqs-ready? prereqs-ready?
     :ready? all-ready?}))

(defn- render-template
  "Loads standalone template resource under `resources/nix-nspawnery/templates/`
  and substitutes `@key@` placeholders cleanly."
  [template-name replacements]
  (let [res-path (str "nix-nspawnery/templates/" template-name)
        url (io/resource res-path)]
    (when-not url
      (throw (ex-info (str "Missing template resource: " res-path) {:resource res-path})))
    (reduce-kv (fn [s k v]
                 (string/replace s (str "@" (name k) "@") (str v)))
               (slurp url :encoding "UTF-8")
               replacements)))

(defn- nix-string-list
  [items]
  (string/join " " (map pr-str items)))

(defn- render-nixos-plan
  [cfg]
  (let [{:keys [cores max_jobs]} (:nix cfg)
        vars {:cores cores :maxJobs max_jobs}]
    {:title "Declarative NixOS module import (`nixosModules.default`)"
     :files
     [{:path "flake.nix / configuration.nix"
       :action "Import `nix-nspawnery.nixosModules.default` and enable `nix-nspawnery.host`"
       :snippet (render-template "nixos-module.nix.in" vars)}
      {:path "configuration.nix (minimal `nix.settings` fallback without flake import)"
       :action "Equivalent inline `nix.settings` snippet if not importing `nixosModules.default`"
       :snippet (render-template "nixos-settings-fallback.nix.in" vars)}]
     :commands ["sudo nixos-rebuild switch --flake .#<host>"
                "nix-nspawnery verify"]}))

(defn- render-local-linux-plan
  [cfg]
  (let [{:keys [cores max_jobs]} (:nix cfg)]
    {:title "Non-NixOS Linux `/etc/nix/nix.conf` and kernel prerequisites"
     :files
     [{:path "/etc/nix/nix.conf"
       :action "Append sandboxed `systemd-nspawn` daemon settings (use `/etc/nix/nix.custom.conf` on Determinate Nix)"
       :snippet (render-template "local-linux-nix.conf.in" {:cores cores :maxJobs max_jobs})}]
     :commands ["sudo systemctl restart nix-daemon"
                "stat -fc %T /sys/fs/cgroup  # expect cgroup2fs"
                "cat /sys/fs/cgroup/cgroup.controllers  # expect cpuset cpu io memory pids"
                "nix-nspawnery verify"]}))

(defn- render-orbstack-darwin-plan
  [cfg _provenance config-manager]
  (let [{:keys [name ssh_user host_name port ssh_key known_hosts_file speed_factor systems supported_features]} (:builder cfg)
        {:keys [cores max_jobs]} (:nix cfg)
        key-path (or ssh_key "/Users/<username>/.orbstack/ssh/id_ed25519")
        kh-path (or known_hosts_file "/Users/<username>/.orbstack/ssh/known_hosts")
        nix-conf-path (if (= :vanilla-macos-determinate config-manager)
                        "/etc/nix/nix.custom.conf"
                        "/etc/nix/nix.conf")
        vars {:name name
              :preset "orbstack"
              :hostName host_name
              :port port
              :sshUser ssh_user
              :sshKey key-path
              :knownHostsFile kh-path
              :cores cores
              :maxJobs max_jobs
              :speedFactor speed_factor
              :systemsCsv (string/join "," systems)
              :systemsNix (nix-string-list systems)
              :featuresCsv (string/join "," supported_features)}]
    (if (= :nix-darwin config-manager)
      {:title "OrbStack NixOS VM + `nix-darwin` (`darwinModules.default`)"
       :files
       [{:path "darwin-configuration.nix"
         :action "Import `nix-nspawnery.darwinModules.default` with absolute local SSH paths (never `~/` or `/nix/store`)"
         :snippet (render-template "darwin-module.nix.in" vars)}
        {:path "orbstack-vm.nix (guest NixOS VM)"
         :action "Import `nix-nspawnery.nixosModules.orbstack-nspawn-host` inside the OrbStack NixOS VM (rebuild with `--impure`)"
         :snippet (render-template "orbstack-vm.nix.in" vars)}]
       :notes ["Inside the OrbStack NixOS VM, run `nixos-rebuild switch --impure --flake ...` so `orbstack-nspawn-host` imports `/etc/nixos/orbstack-defaults.nix` rather than the pure-eval `lxc-container.nix` fallback."]
       :commands [(str "orbctl create nixos " name " --arch arm64")
                  "sudo darwin-rebuild switch --flake .#<host>"
                  (str "nix store info --store ssh-ng://" ssh_user "@" name " --json")
                  "nix-nspawnery verify"]}
      (let [daemon-service (if (= :vanilla-macos-determinate config-manager)
                             "system/systems.determinate.nix-daemon"
                             "system/org.nixos.nix-daemon")]
        {:title (str "OrbStack NixOS VM + vanilla macOS (" nix-conf-path ")")
         :files
         [{:path (str "/etc/ssh/ssh_config.d/100-" name ".conf")
           :action "Install root-readable loopback SSH drop-in for `nix-daemon` (absolute key paths only)"
           :snippet (render-template "ssh-builder.conf.in" vars)}
          {:path "/etc/nix/machines"
           :action "Register the OrbStack `aarch64-linux` builder without `kvm`"
           :snippet (render-template "nix-machines.in" vars)}
          {:path nix-conf-path
           :action "Enable distributed builds and builder cache substitution"
           :snippet (render-template "vanilla-macos-nix.conf.in" vars)}
          {:path "orbstack-vm.nix (guest NixOS VM)"
           :action "Import `nix-nspawnery.nixosModules.orbstack-nspawn-host` inside the OrbStack NixOS VM (rebuild with `--impure`)"
           :snippet (render-template "orbstack-vm.nix.in" vars)}]
         :notes ["Inside the OrbStack NixOS VM, apply `nixosModules.orbstack-nspawn-host` with `--impure` so `/etc/nixos/orbstack-defaults.nix` is imported (on OrbStack `v2.3.0+`, you can also pass `--config` directly to `orbctl create`)."]
         :commands [(str "orbctl create nixos " name " --arch arm64")
                    (str "sudo launchctl kickstart -k " daemon-service)
                    (str "nix store info --store ssh-ng://" ssh_user "@" name " --json")
                    "nix-nspawnery verify"]}))))

(defn- render-nix-darwin-linux-builder-plan
  [_cfg _provenance _cm]
  {:title "Open-source `nix-darwin` built-in `nix.linux-builder`"
   :files
   [{:path "darwin-configuration.nix"
     :action "Enable `nix.linux-builder` with container `supportedFeatures` and guest `use-cgroups = true`"
     :snippet (render-template "nix-darwin-linux-builder.nix.in" {})}]
   :commands ["sudo darwin-rebuild switch --flake .#<host>"
              "nix store info --store ssh-ng://builder@linux-builder --json"
              "nix-nspawnery verify"]})

(defn- render-remote-linux-builder-plan
  [cfg provenance config-manager]
  (let [{:keys [name ssh_user host_name port ssh_key known_hosts_file speed_factor systems supported_features]} (:builder cfg)
        {:keys [cores max_jobs]} (:nix cfg)
        host-from-default? (= :defaults (get-in provenance [[:builder :host_name] :source] :defaults))
        port-from-default? (= :defaults (get-in provenance [[:builder :port] :source] :defaults))
        remote-host (if host-from-default? "linux-builder.example.internal" host_name)
        remote-port (if port-from-default? 22 port)
        key-path (or ssh_key "/var/root/.ssh/id_ed25519")
        kh-path (or known_hosts_file "/var/root/.ssh/known_hosts")
        nix-conf-path (if (= :vanilla-macos-determinate config-manager)
                        "/etc/nix/nix.custom.conf"
                        "/etc/nix/nix.conf")
        vars {:name name
              :preset "custom"
              :hostName remote-host
              :port remote-port
              :sshUser ssh_user
              :sshKey key-path
              :knownHostsFile kh-path
              :cores cores
              :maxJobs max_jobs
              :speedFactor speed_factor
              :systemsCsv (string/join "," systems)
              :systemsNix (nix-string-list systems)
              :featuresCsv (string/join "," supported_features)
              :featuresNix (nix-string-list supported_features)}]
    {:title "Remote LAN/Tailscale Linux NixOS builder"
     :files
     (vec
      (concat
       [{:path "remote-host/configuration.nix"
         :action "Enable `nix-nspawnery.host` on the remote Linux NixOS host"
         :snippet (render-template "remote-host-nixos.nix.in" vars)}]
       (case config-manager
         :nix-darwin
         [{:path "darwin-configuration.nix"
           :action "Import `darwinModules.default` with `preset = \"custom\"`"
           :snippet (render-template "darwin-module.nix.in" vars)}]
         :nixos
         [{:path "configuration.nix"
           :action "Configure declarative NixOS distributed builds (`nix.buildMachines`)"
           :snippet (render-template "nixos-remote-builder.nix.in" vars)}]
         [{:path "/etc/nix/machines"
           :action "Register the remote Linux builder"
           :snippet (render-template "nix-machines.in" vars)}
          {:path nix-conf-path
           :action "Enable distributed builds and builder cache substitution"
           :snippet (render-template "vanilla-macos-nix.conf.in" vars)}])))
     :commands [(str "nix store info --store ssh-ng://" ssh_user "@" name " --json")
                "nix-nspawnery verify"]}))

(defn- render-generic-vm-plan
  [backend cfg provenance config-manager]
  (let [base (render-remote-linux-builder-plan cfg provenance config-manager)]
    (assoc base
           :title (str (:name backend) " — manual NixOS guest + `/etc/nix/machines`")
           :notes (:caveats backend))))

(def ^:private plan-renderers
  {"local-nixos" (fn [_b cfg _prov _cm] (render-nixos-plan cfg))
   "local-linux" (fn [_b cfg _prov _cm] (render-local-linux-plan cfg))
   "orbstack-nixos" (fn [_b cfg prov cm] (render-orbstack-darwin-plan cfg prov cm))
   "nix-darwin-linux-builder" (fn [_b cfg prov cm] (render-nix-darwin-linux-builder-plan cfg prov cm))
   "remote-linux-builder" (fn [_b cfg prov cm] (render-remote-linux-builder-plan cfg prov cm))
   "lima-nixos" render-generic-vm-plan
   "utm-nixos" render-generic-vm-plan})

(defn default-single-backend
  "Returns the single default backend entry when a unique clean path applies
  (such as `local-nixos` on NixOS or `local-linux` on non-NixOS Linux, or when
  only one included backend applies), otherwise nil."
  [cat snapshot]
  (let [host-os (:os snapshot)
        cm (:config-manager snapshot)
        included (catalog/included-backends-for-host cat host-os cm)]
    (cond
      (and (= :linux host-os)
           (some #(#{"local-nixos" "local-linux"} (:id %)) included))
      (first (filter #(#{"local-nixos" "local-linux"} (:id %)) included))

      (= 1 (count included))
      (first included)

      :else nil)))

(defn build-plan
  "Builds a declarative configuration plan for `backend-id` tailored to
  `snapshot` and `cfg` (never mutating host state). Rejects unknown or
  `rejected`-disposition backends with structured errors."
  ([cat snapshot cfg backend-id]
   (build-plan cat snapshot cfg {} backend-id))
  ([cat snapshot cfg provenance backend-id]
   (let [all-ids (mapv :id (:backends cat))]
     (if-let [backend (catalog/find-backend cat backend-id)]
       (cond
         (= "rejected" (:disposition backend))
         (result/err :plan/rejected-backend
                     (str "Backend `" backend-id "` is rejected: "
                          (or (:rejection_reason backend) (:summary backend)))
                     [:backend])

         (not (some #{(name (:os snapshot))} (:host_os backend)))
         (result/err :plan/incompatible-os
                     (str "Backend `" backend-id "` applies to "
                          (string/join ", " (:host_os backend))
                          ", not `" (name (:os snapshot)) "`")
                     [:backend])

         (not (some #{(name (:config-manager snapshot))} (:config_managers backend)))
         (result/err :plan/incompatible-config-manager
                     (str "Backend `" backend-id "` requires one of "
                          (string/join ", " (:config_managers backend))
                          " (detected `" (name (:config-manager snapshot)) "`)")
                     [:backend])

         :else
         (let [renderer (get plan-renderers (:plan_template backend) render-generic-vm-plan)
               plan-body (renderer backend cfg provenance (:config-manager snapshot))]
           (result/ok (assoc plan-body
                             :backend backend
                             :host-os (name (:os snapshot))
                             :config-manager (name (:config-manager snapshot))
                             :host-nspawn-caveats (:host-nspawn-caveats cat)))))
       (let [hint (defaults/closest-key (keyword backend-id) (map keyword all-ids))]
         (result/err :plan/unknown-backend
                     (str "Unknown backend `" backend-id "`"
                          (when hint (str " (did you mean `" hint "`?)"))
                          "; available: " (string/join ", " all-ids))
                     [:backend]))))))

(defn resolve-host
  "Evaluates `snapshot` and resolves one of four deterministic outcomes:
  - `:ready` (exit `0`) when all 4 capability predicates hold (unless an
    explicit `--backend` CLI flag forces plan rendering).
  - `:ready-to-verify` (exit `0`) when all 3 observable prerequisites hold and
    no explicit `--backend` CLI flag forces plan rendering.
  - `:plan` (exit `0`) when a backend preference applies or a single clean
    local backend applies.
  - `:needs-preference` (exit `3`) when multiple valid backends apply and no
    preference is set."
  ([cat snapshot cfg]
   (resolve-host cat snapshot cfg {}))
  ([cat snapshot cfg {:keys [provenance explicit-backend?]
                      :or {provenance {} explicit-backend? false}}]
   (let [eval-res (evaluate-capabilities snapshot)
         preferred (:backend cfg)
         host-os (:os snapshot)
         cm (:config-manager snapshot)
         host-options (catalog/backends-for-host cat host-os)]
     (cond
       (and explicit-backend? (some? preferred))
       (result/let-ok [plan (build-plan cat snapshot cfg provenance preferred)]
         (result/ok {:status :plan
                     :exit-code (:ok exit-codes)
                     :evaluation eval-res
                     :snapshot snapshot
                     :plan plan
                     :options host-options}))

       (:ready? eval-res)
       (result/ok {:status :ready
                   :exit-code (:ok exit-codes)
                   :evaluation eval-res
                   :snapshot snapshot
                   :options host-options})

       (:prereqs-ready? eval-res)
       (result/ok {:status :ready-to-verify
                   :exit-code (:ok exit-codes)
                   :evaluation eval-res
                   :snapshot snapshot
                   :options host-options
                   :message "All observable host prerequisites are satisfied; run `nix-nspawnery verify` to complete Proof of life."})

       (some? preferred)
       (result/let-ok [plan (build-plan cat snapshot cfg provenance preferred)]
         (result/ok {:status :plan
                     :exit-code (:ok exit-codes)
                     :evaluation eval-res
                     :snapshot snapshot
                     :plan plan
                     :options host-options}))

       :else
       (if-let [single (default-single-backend cat snapshot)]
         (result/let-ok [plan (build-plan cat snapshot cfg provenance (:id single))]
           (result/ok {:status :plan
                       :exit-code (:ok exit-codes)
                       :evaluation eval-res
                       :snapshot snapshot
                       :plan plan
                       :options host-options}))
         (result/ok {:status :needs-preference
                     :exit-code (:needs-preference exit-codes)
                     :evaluation eval-res
                     :snapshot snapshot
                     :options host-options
                     :message (str "Multiple valid backends apply on `" (name host-os)
                                   "` (`" (name cm) "`). Choose one via `--backend <id>` "
                                   "or save `backend: <id>` in `$XDG_CONFIG_HOME/nix-nspawnery/config.yaml`.")}))))))

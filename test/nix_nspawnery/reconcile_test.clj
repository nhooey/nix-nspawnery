(ns nix-nspawnery.reconcile-test
  (:require
   [cheshire.core :as json]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [nix-nspawnery.catalog :as catalog]
   [nix-nspawnery.compose :as compose]
   [nix-nspawnery.defaults :as defaults]
   [nix-nspawnery.ir :as ir]
   [nix-nspawnery.reconcile :as reconcile]
   [nix-nspawnery.render :as render]))

(def ^:private linux-ready-snapshot
  {:os :linux
   :arch "x86_64-linux"
   :config-manager :nixos
   :nix-flavor :nixos
   :nix-daemon-reachable? true
   :kernel {:systemd-nspawn? true
            :cgroup-fs "cgroup2fs"
            :cgroup-controllers ["cpuset" "cpu" "io" "memory" "pids"]
            :var-tmp-fs "btrfs"
            :nftables? true
            :sch-netem? true
            :dev-net-tun? true
            :dev-kvm? false
            :bridge-nf-call-iptables? true}
   :nix-config {:experimental-features ["nix-command" "flakes" "auto-allocate-uids" "cgroups"]
                :auto-allocate-uids true
                :use-cgroups true
                :system-features ["nixos-test" "benchmark" "big-parallel" "uid-range" "devnet"]
                :sandbox-paths ["/dev/net"]}
   :machines []
   :builder-probes []
   :vm-runtimes {}
   :smoke-test {:status :passed :elapsed-seconds 5.0}})

(def ^:private darwin-unready-snapshot
  {:os :darwin
   :arch "aarch64-darwin"
   :config-manager :nix-darwin
   :nix-flavor :nix-darwin
   :nix-daemon-reachable? true
   :nix-config {:builders-use-substitutes false}
   :machines []
   :builder-probes []
   :vm-runtimes {:orbctl :stopped}
   :smoke-test {:status :not-run}})

(def ^:private darwin-stopped-vm-snapshot
  {:os :darwin
   :arch "aarch64-darwin"
   :config-manager :vanilla-macos-determinate
   :nix-flavor :determinate
   :nix-daemon-reachable? true
   :nix-config {:builders-use-substitutes true}
   :machines [{:uri "ssh-ng://orbstack-nspawn@orbstack-nspawn"
               :user "orbstack-nspawn"
               :host "orbstack-nspawn"
               :systems ["aarch64-linux"]
               :supported-features ["nixos-test" "uid-range" "devnet" "big-parallel" "benchmark"]}]
   :builder-probes [{:uri "ssh-ng://orbstack-nspawn@orbstack-nspawn"
                     :host "orbstack-nspawn"
                     :status :vm-stopped
                     :trusted? false}]
   :vm-runtimes {:orbctl :stopped}
   :smoke-test {:status :not-run}})

(def ^:private darwin-prereqs-ready-snapshot
  (assoc darwin-stopped-vm-snapshot
         :builder-probes [{:uri "ssh-ng://orbstack-nspawn@orbstack-nspawn"
                           :host "orbstack-nspawn"
                           :status :reachable
                           :trusted? true}]
         :vm-runtimes {:orbctl :running}
         :smoke-test {:status :not-run}))

(def ^:private darwin-ready-snapshot
  (assoc darwin-prereqs-ready-snapshot
         :smoke-test {:status :passed :elapsed-seconds 6.34}))

(deftest shipped-defaults-and-layered-config-test
  (testing "shipped defaults.yaml parses and matches closed Malli schema"
    (let [res (defaults/resolve-config)]
      (is (result/ok? res))
      (is (= "tree" (get-in res [:value :config :format])))
      (is (= "auto" (get-in res [:value :config :nix :linux_system])))
      (is (= 4 (get-in res [:value :config :nix :cores])))
      (is (= 2 (get-in res [:value :config :builder :speed_factor])))
      (is (= :defaults (get-in res [:value :provenance [:nix :cores] :source])))))

  (testing "empty user YAML yields exact defaults"
    (let [base (defaults/resolve-config)
          empty-user (defaults/resolve-config {:user-yaml ""})]
      (is (= (:config (:value base)) (:config (:value empty-user))))))

  (testing "sparse overrides merge maps recursively, replace vectors whole, and support typed env vars"
    (let [res (defaults/resolve-config
               {:user-yaml "builder:\n  systems:\n    - x86_64-linux\n  port: 2222\n"
                :env {"NIX_NSPAWNERY_FORMAT" "json"
                      "NIX_NSPAWNERY_NIX_CORES" "6"
                      "NIX_NSPAWNERY_PROBE_WAKE_STOPPED_VMS" "false"}
                :flags {:backend "orbstack-nixos"}})]
      (is (result/ok? res))
      (let [{:keys [config provenance]} (:value res)]
        (is (= ["x86_64-linux"] (get-in config [:builder :systems])))
        (is (= 2222 (get-in config [:builder :port])))
        (is (= 6 (get-in config [:nix :cores])))
        (is (= "orbstack-nspawn" (get-in config [:builder :name])))
        (is (= "json" (:format config)))
        (is (= "orbstack-nixos" (:backend config)))
        (is (= :user (get-in provenance [[:builder :systems] :source])))
        (is (= :defaults (get-in provenance [[:builder :name] :source])))
        (is (= :env (get-in provenance [[:nix :cores] :source])))
        (is (= :flag (get-in provenance [[:backend] :source]))))))

  (testing "unknown keys fail with schema-derived closest-key suggestions and bad env types fail cleanly"
    (let [res (defaults/resolve-config {:user-yaml "backnd: orbstack-nixos\n"})
          nested (defaults/resolve-config {:user-yaml "nix:\n  corez: 4\n"})
          bad-env (defaults/resolve-config {:env {"NIX_NSPAWNERY_NIX_CORES" "not-an-int"}})
          bad-bool (defaults/resolve-config {:env {"NIX_NSPAWNERY_PROBE_WAKE_STOPPED_VMS" "maybe"}})]
      (is (result/err? res))
      (is (some #(string/includes? (:message %) "did you mean `backend`?") (:errors res)))
      (is (result/err? nested))
      (is (some #(string/includes? (:message %) "did you mean `cores`?") (:errors nested)))
      (is (result/err? bad-env))
      (is (result/err? bad-bool)))))

(deftest catalog-loading-and-negative-policies-test
  (testing "real citena project loads cleanly and explicit missing path does not silently fall back"
    (let [cat-res (catalog/load-catalog "citena" {:allow-bundled-fallback? false})
          missing-res (catalog/load-catalog "/nonexistent/citena/dir" {:allow-bundled-fallback? false})]
      (is (result/ok? cat-res) (pr-str cat-res))
      (is (result/err? missing-res))
      (is (= :catalog/not-found (:code (first (:errors missing-res)))))))

  (testing "referential-integrity policy rejects unknown and non-public witnesses on both backends and caveats"
    (let [sources {:s1 {:witness {:witness_id "w-pub" :kind :web_doc :visibility :public}}
                   :s2 {:witness {:witness_id "w-priv" :kind :local_file :visibility :private}}}
          bad-doc {:schema_version 1
                   :host_nspawn_caveats [{:id "c1" :summary "s" :witness_ids ["w-priv" "w-missing"]}]
                   :backends [{:id "b1" :citation_ids ["missing-src"] :witness_ids ["w-priv"]}]}
          findings ((catalog/referential-integrity-policy-check bad-doc sources) nil nil nil {})
          codes (set (map :code findings))]
      (is (contains? codes :policy/missing-backend-citation))
      (is (contains? codes :policy/non-public-backend-witness))
      (is (contains? codes :policy/non-public-caveat-witness))
      (is (contains? codes :policy/missing-caveat-witness)))))

(deftest capability-evaluation-and-builder-join-test
  (testing "ready Linux host satisfies all 4 capabilities and resolves x86_64-linux auto system"
    (let [ev (reconcile/evaluate-capabilities linux-ready-snapshot)
          cfg (:config (:value (defaults/resolve-config)))]
      (is (:ready? ev))
      (is (:prereqs-ready? ev))
      (is (= "x86_64-linux" (reconcile/resolve-linux-system cfg linux-ready-snapshot)))))

  (testing "macOS builder join prevents unrelated reachable builder from satisfying container capability (B2)"
    (let [mismatched {:os :darwin
                      :arch "aarch64-darwin"
                      :config-manager :nix-darwin
                      :nix-flavor :nix-darwin
                      :nix-daemon-reachable? true
                      :nix-config {:builders-use-substitutes true}
                      :machines [{:uri "ssh-ng://plain@plain-host"
                                  :host "plain-host"
                                  :systems ["aarch64-linux"]
                                  :supported-features ["big-parallel"]}
                                 {:uri "ssh-ng://orb@orb-nspawn"
                                  :host "orb-nspawn"
                                  :systems ["aarch64-linux"]
                                  :supported-features ["nixos-test" "uid-range" "devnet"]}]
                      :builder-probes [{:uri "ssh-ng://plain@plain-host"
                                        :host "plain-host"
                                        :status :reachable
                                        :trusted? true}
                                       {:uri "ssh-ng://orb@orb-nspawn"
                                        :host "orb-nspawn"
                                        :status :vm-stopped
                                        :trusted? false}]
                      :vm-runtimes {:orbctl :stopped}
                      :smoke-test {:status :not-run}}
          ev (reconcile/evaluate-capabilities mismatched)
          by-id (into {} (map (juxt :id identity)) (:capabilities ev))]
      (is (not (:satisfied? (:linux-container-kernel by-id))))
      (is (not (:satisfied? (:non-interactive-build-path by-id))))
      (is (not (:prereqs-ready? ev)))))

  (testing "non-KVM Linux VM advertising kvm and non-btrfs /var/tmp emit warnings"
    (let [bad (-> linux-ready-snapshot
                  (update-in [:nix-config :system-features] conj "kvm")
                  (assoc-in [:kernel :var-tmp-fs] "tmpfs"))
          ev (reconcile/evaluate-capabilities bad)
          by-id (into {} (map (juxt :id identity)) (:capabilities ev))]
      (is (some #(string/includes? % "strip `kvm`") (:warnings (:nix-daemon-sandbox-features by-id))))
      (is (some #(string/includes? % "btrfs") (:warnings (:linux-container-kernel by-id)))))))

(deftest resolution-and-archetype-plans-test
  (let [cat (:value (catalog/load-catalog "citena"))
        {:keys [config provenance]} (:value (defaults/resolve-config))]
    (testing "macOS with unmet prerequisites and no preference exits 3 (needs-preference)"
      (let [res (reconcile/resolve-host cat darwin-unready-snapshot config {:provenance provenance})]
        (is (result/ok? res))
        (let [val (:value res)
              view (ir/resolve-view val)
              tree (render/render-tree view)]
          (is (= :needs-preference (:status val)))
          (is (= 3 (:exit-code val)))
          (is (= "orbstack-nixos" (:id (first (:included_backends view)))))
          (is (= #{"docker-desktop" "podman-machine"} (set (map :id (:rejected_backends view)))))
          (is (string/includes? tree "orbstack-nixos"))
          (is (string/includes? tree "docker-desktop")))))

    (testing "macOS with all 3 observable prerequisites ready resolves to :ready-to-verify (exit 0), not exit 3 (B3)"
      (let [res (reconcile/resolve-host cat darwin-prereqs-ready-snapshot config {:provenance provenance})]
        (is (result/ok? res))
        (is (= :ready-to-verify (:status (:value res))))
        (is (= 0 (:exit-code (:value res))))))

    (testing "ready host resolves to :ready even when user config saves a backend (B3)"
      (let [cfg-with-saved (assoc config :backend "orbstack-nixos")
            res (reconcile/resolve-host cat darwin-ready-snapshot cfg-with-saved {:provenance provenance})
            forced (reconcile/resolve-host cat darwin-ready-snapshot cfg-with-saved {:provenance provenance
                                                                                     :explicit-backend? true})]
        (is (= :ready (:status (:value res))))
        (is (= :plan (:status (:value forced))))))

    (testing "NixOS plan includes both module import and raw nix.settings fallback, plus host-nspawn caveats in tree"
      (let [unready-nixos (assoc-in linux-ready-snapshot [:nix-config :use-cgroups] false)
            res (reconcile/resolve-host cat unready-nixos config {:provenance provenance})
            plan (:plan (:value res))
            tree (render/render-tree (ir/plan-view plan))]
        (is (= :plan (:status (:value res))))
        (is (= 2 (count (:files plan))))
        (is (string/includes? (get-in plan [:files 0 :snippet]) "nixosModules.default"))
        (is (string/includes? (get-in plan [:files 1 :snippet]) "extra-sandbox-paths"))
        (is (string/includes? tree "Host systemd-nspawn constraints:"))))

    (testing "NixOS remote-linux-builder emits declarative nix.buildMachines and respects deliberate 127.0.0.1 override"
      (let [tunnel-cfg (:value (defaults/resolve-config
                                {:user-yaml "builder:\n  host_name: 127.0.0.1\n  port: 32222\n"}))
            res (reconcile/build-plan cat linux-ready-snapshot (:config tunnel-cfg) (:provenance tunnel-cfg) "remote-linux-builder")
            snippet (get-in res [:value :files 1 :snippet])]
        (is (result/ok? res))
        (is (string/includes? snippet "distributedBuilds = true"))
        (is (string/includes? snippet "hostName = \"127.0.0.1\""))))

    (testing "OrbStack macOS plan includes --impure warning and vanilla Determinate targets nix.custom.conf"
      (let [nix-darwin-res (reconcile/build-plan cat darwin-unready-snapshot config provenance "orbstack-nixos")
            det-res (reconcile/build-plan cat darwin-stopped-vm-snapshot config provenance "orbstack-nixos")]
        (is (result/ok? nix-darwin-res))
        (is (some #(string/includes? % "--impure") (:notes (:value nix-darwin-res))))
        (is (some #(= "/etc/nix/nix.custom.conf" (:path %)) (:files (:value det-res))))))

    (testing "compose verify-catalog and README composition include all secondary caveats and diff summary"
      (let [v (compose/verify-catalog "citena")
            readme-res (compose/compose-readme "citena")]
        (is (result/ok? v) (pr-str v))
        (is (result/ok? readme-res))
        (is (string/includes? (:value readme-res) "CONFIG_BRIDGE_NETFILTER=y"))
        (is (string/includes? (:value readme-res) "orbctl status"))
        (is (string/includes? (compose/line-diff-summary "a\nb" "a\nc") "+ c"))))))

(def ^:private decoupled-snapshot-gen
  (gen/let [os (gen/elements [:linux :darwin])
            cm (if (= :linux os)
                 (gen/elements [:nixos :non-nixos-linux])
                 (gen/elements [:nix-darwin :vanilla-macos-determinate :vanilla-macos-upstream]))
            arch (if (= :linux os)
                   (gen/elements ["aarch64-linux" "x86_64-linux"])
                   (gen/elements ["aarch64-darwin" "x86_64-darwin"]))
            daemon-ok? gen/boolean
            nspawn? gen/boolean
            cgroup2? gen/boolean
            nft? gen/boolean
            netem? gen/boolean
            auto-uids? gen/boolean
            use-cgroups? gen/boolean
            has-uid-range? gen/boolean
            has-devnet? gen/boolean
            has-sandbox-devnet? gen/boolean
            m-has-features? gen/boolean
            probe-status (gen/elements [:reachable :vm-stopped :orbstack-unknown :unreachable])
            probe-trusted? gen/boolean
            smoke-status (gen/elements [:not-run :passed :failed])]
    {:os os
     :arch arch
     :config-manager cm
     :nix-flavor cm
     :nix-daemon-reachable? daemon-ok?
     :kernel {:systemd-nspawn? nspawn?
              :cgroup-fs (if cgroup2? "cgroup2fs" "tmpfs")
              :cgroup-controllers (if cgroup2? ["cpuset" "cpu" "io" "memory" "pids"] [])
              :var-tmp-fs "btrfs"
              :nftables? nft?
              :sch-netem? netem?
              :dev-net-tun? true
              :dev-kvm? false
              :bridge-nf-call-iptables? false}
     :nix-config {:experimental-features (if auto-uids?
                                           ["nix-command" "flakes" "auto-allocate-uids" "cgroups"]
                                           ["nix-command"])
                  :auto-allocate-uids auto-uids?
                  :use-cgroups use-cgroups?
                  :system-features (cond-> ["nixos-test"]
                                     has-uid-range? (conj "uid-range")
                                     has-devnet? (conj "devnet"))
                  :sandbox-paths (if has-sandbox-devnet? ["/dev/net"] [])
                  :builders-use-substitutes true}
     :machines [{:uri "ssh-ng://b@b"
                 :user "b"
                 :host "b"
                 :systems ["aarch64-linux"]
                 :supported-features (if m-has-features?
                                       ["nixos-test" "uid-range" "devnet"]
                                       ["big-parallel"])}]
     :builder-probes [{:uri "ssh-ng://b@b"
                       :host "b"
                       :status probe-status
                       :trusted? probe-trusted?}]
     :vm-runtimes {}
     :smoke-test {:status smoke-status}}))

(deftest reconcile-and-render-properties-test
  (let [cat (:value (catalog/load-catalog "citena"))
        {:keys [config provenance]} (:value (defaults/resolve-config))
        prop-res
        (tc/quick-check
         100
         (prop/for-all [snap decoupled-snapshot-gen]
                       (let [r1 (reconcile/resolve-host cat snap config {:provenance provenance})
                             r2 (reconcile/resolve-host cat snap config {:provenance provenance})]
                         (and (result/ok? r1)
                              (= r1 r2)
                              (let [v (:value r1)
                                    ev (:evaluation v)
                                    st (:status v)
                                    view (ir/resolve-view v)
                                    j1 (render/render-json view)
                                    j2 (render/render-json view)
                                    parsed (json/parse-string j1 true)]
                                (and (= j1 j2)
                                     (= 4 (count (:capabilities parsed)))
                                     (= (= :ready st) (:ready? ev))
                                     (= (= :ready-to-verify st) (and (not (:ready? ev)) (:prereqs-ready? ev)))
                                     (= (= :needs-preference st) (= 3 (:exit-code v)))
                                     (if (= :needs-preference st)
                                       (> (count (:included_backends view)) 1)
                                       (= 0 (:exit-code v)))
                                     (string? (render/render-tree view))))))))]
    (is (:pass? prop-res) (pr-str prop-res))))

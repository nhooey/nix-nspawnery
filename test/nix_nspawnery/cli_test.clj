(ns nix-nspawnery.cli-test
  (:require
   [cheshire.core :as json]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [nix-nspawnery.catalog :as catalog]
   [nix-nspawnery.cli :as cli]
   [nix-nspawnery.defaults :as defaults]
   [nix-nspawnery.shell.probe :as probe]
   [nix-nspawnery.shell.verify :as verify])
  (:import
   (java.io IOException)))

(def ^:private stub-darwin-unready
  {:os :darwin
   :arch "aarch64-darwin"
   :config-manager :nix-darwin
   :nix-flavor :nix-darwin
   :nix-daemon-reachable? true
   :nix-config {:builders-use-substitutes true}
   :machines []
   :builder-probes []
   :vm-runtimes {:orbctl :stopped}
   :smoke-test {:status :not-run}})

(def ^:private stub-linux-ready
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
            :bridge-nf-call-iptables? false}
   :nix-config {:experimental-features ["nix-command" "flakes" "auto-allocate-uids" "cgroups"]
                :auto-allocate-uids true
                :use-cgroups true
                :system-features ["nixos-test" "uid-range" "devnet"]
                :sandbox-paths ["/dev/net"]}
   :machines []
   :builder-probes []
   :vm-runtimes {}
   :smoke-test {:status :passed :elapsed-seconds 5.0}})

(deftest probe-parsers-and-non-waking-guard-test
  (testing "URI parser strips query params, handles scheme-less user@host, and preserves port"
    (is (= {:scheme "ssh-ng" :user "orb" :host "orb-nixos" :port nil}
           (probe/parse-machine-uri "ssh-ng://orb@orb-nixos?compress=true")))
    (is (= {:scheme "ssh" :user "myvm" :host "orb" :port nil}
           (probe/parse-machine-uri "myvm@orb")))
    (is (= {:scheme "ssh-ng" :user "nspawn" :host "127.0.0.1" :port 32222}
           (probe/parse-machine-uri "ssh-ng://nspawn@127.0.0.1:32222"))))

  (testing "machines parser strips trailing # comments and expands @file includes with cycle guard"
    (let [files {"/etc/nix/extra.machines"
                 (str "ssh-ng://b@b aarch64-linux - 2 1 nixos-test,uid-range - - # trailing comment\n"
                      "@/etc/nix/machines\n")}
          parsed (probe/parse-machines-text
                  "@/etc/nix/extra.machines\n"
                  {:read-file-fn files :visited #{"/etc/nix/machines"}})]
      (is (= 1 (count parsed)))
      (is (= "b" (:host (first parsed))))
      (is (= [] (:mandatory-features (first parsed))))))

  (testing "SSH config parser detects 127.0.0.1:32222 OrbStack aliases including default `nspawn-builder`"
    (let [cfg "Host nspawn-builder\n  HostName 127.0.0.1\n  Port 32222\n  User nspawn-builder\n\nHost lan\n  HostName 10.0.0.5\n  Port 22\n"
          aliases (probe/parse-orbstack-ssh-aliases cfg)]
      (is (contains? aliases "nspawn-builder"))
      (is (not (contains? aliases "lan")))))

  (testing "non-waking OrbStack guard blocks SSH on stopped/starting/unknown VMs and user-routed URIs (B1)"
    (let [invoked (atom [])
          fake-runner (fn [argv _opts]
                        (swap! invoked conj argv)
                        (result/ok {:exit 0 :timed-out? false :exceeded? false
                                    :stdout "{\"trusted\":1}" :stderr ""}))
          cfg (:probe (:config (:value (defaults/resolve-config))))
          machines [{:uri "ssh-ng://nspawn-builder@nspawn-builder" :user "nspawn-builder" :host "nspawn-builder"}
                    {:uri "ssh-ng://stopped-vm@orb" :user "stopped-vm" :host "orb"}
                    {:uri "ssh-ng://running-vm@127.0.0.1:32222" :user "running-vm" :host "127.0.0.1" :port 32222}
                    {:uri "ssh-ng://lan@lan-box" :user "lan" :host "lan-box"}]
          ;; Case 1: orbctl running with running-vm up and stopped-vm/nspawn-builder stopped
          res1 (probe/probe-remote-builders
                machines
                {:status :running :vms {"running-vm" :running "stopped-vm" :stopped "nspawn-builder" :stopped}}
                {:probe-cfg cfg :ssh-aliases #{"nspawn-builder"} :cmd-runner fake-runner})
          ;; Case 2: orbctl status unknown (e.g. orbctl list failed) fails closed
          res2 (probe/probe-remote-builders
                [(first machines)]
                {:status :unknown :vms nil}
                {:probe-cfg cfg :ssh-aliases #{"nspawn-builder"} :cmd-runner fake-runner})]
      (is (= [:vm-stopped :vm-stopped :reachable :reachable] (mapv :status res1)))
      (is (= 2 (count @invoked)))
      (is (= [:orbstack-unknown] (mapv :status res2)))))

  (testing "classify-orbctl-status inspects stdout Stopped even on exit 0"
    (is (= :stopped (probe/classify-orbctl-status {:exit 0 :timed-out? false :stdout "Stopped\n"})))
    (is (= :starting (probe/classify-orbctl-status {:exit 2 :timed-out? false :stdout "Starting"})))
    (is (= :unknown (probe/classify-orbctl-status {:exit 0 :timed-out? true :stdout ""}))))

  (testing "linux-kernel-module-present? supports modules.builtin, /proc/config.gz, and anchored /proc/modules (B8)"
    (is (probe/linux-kernel-module-present?
         {:modules-builtin "kernel/net/sched/sch_netem.ko\n"}
         "sch_netem" "net/sched/sch_netem.ko" "CONFIG_NET_SCH_NETEM"))
    (is (probe/linux-kernel-module-present?
         {:proc-config "CONFIG_NET_SCH_NETEM=y\n"}
         "sch_netem" "net/sched/sch_netem.ko" "CONFIG_NET_SCH_NETEM"))
    (is (not (probe/linux-kernel-module-present?
              {:proc-modules "not_sch_netem 1234 0 -\n"}
              "sch_netem" "net/sched/sch_netem.ko" "CONFIG_NET_SCH_NETEM"))))

  (testing "run-bounded-cmd enforces timeout, output cap, and scrubbed env without deadlocking (B7)"
    (let [ok-r (probe/run-bounded-cmd ["sh" "-c" "printf 'ok'"]
                                      {:timeout-seconds 5 :max-output-bytes 1024})
          to-r (probe/run-bounded-cmd ["sh" "-c" "sleep 5"]
                                      {:timeout-seconds 1 :max-output-bytes 1024})
          cap-r (probe/run-bounded-cmd ["sh" "-c" "dd if=/dev/zero bs=1024 count=64 2>/dev/null"]
                                       {:timeout-seconds 5 :max-output-bytes 512})]
      (is (result/ok? ok-r))
      (is (= "ok" (:stdout (:value ok-r))))
      (is (result/ok? to-r))
      (is (true? (:timed-out? (:value to-r))))
      (is (result/ok? cap-r))
      (is (true? (:exceeded? (:value cap-r)))))))

(deftest verify-runner-test
  (let [cfg (:config (:value (defaults/resolve-config)))]
    (testing "verify fails early with failing-capabilities when prerequisites are unmet"
      (let [called? (atom false)
            res (verify/run-smoke-test cfg {:snapshot stub-darwin-unready
                                            :cmd-runner (fn [& _] (reset! called? true) (result/ok {:exit 0}))})]
        (is (result/ok? res))
        (is (false? (:passed? (:value res))))
        (is (false? @called?))
        (is (seq (:failing-capabilities (:value res))))))

    (testing "verify resolves auto linux_system to x86_64-linux on x86_64-linux host and flags :exceeded?"
      (let [seen-argv (atom nil)
            ok-res (verify/run-smoke-test cfg {:snapshot stub-linux-ready
                                               :cmd-runner (fn [argv _]
                                                             (reset! seen-argv argv)
                                                             (result/ok {:exit 0 :timed-out? false :exceeded? false :stdout "" :stderr ""}))})
            exc-res (verify/run-smoke-test cfg {:snapshot stub-linux-ready
                                                :cmd-runner (fn [_ _]
                                                              (result/ok {:exit 0 :timed-out? false :exceeded? true :stdout "" :stderr ""}))})]
        (is (true? (:passed? (:value ok-res))))
        (is (some #(string/includes? % "legacyPackages.x86_64-linux.tests.nspawn-chaos-smoke") @seen-argv))
        (is (false? (:passed? (:value exc-res))))
        (is (string/includes? (:message (:value exc-res)) "max_output_bytes"))))))

(deftest cli-subcommands-and-exit-codes-test
  (let [cat (:value (catalog/load-catalog "citena"))
        base-adapters {:catalog cat
                       :env {}
                       :read-file-fn (constantly nil)}]
    (testing "--help, help, and --version exit 0"
      (let [h (cli/run-cli ["--help"] base-adapters)
            h2 (cli/run-cli ["help"] base-adapters)
            v (cli/run-cli ["--version"] base-adapters)]
        (is (= 0 (:exit h)))
        (is (= 0 (:exit h2)))
        (is (string/includes? (:out h) "config show"))
        (is (= 0 (:exit v)))
        (is (string/includes? (:out v) "0.1.0"))))

    (testing "`--backend help` and `--backend -V` are not hijacked by help/version (B11)"
      (let [r1 (cli/run-cli ["plan" "--backend" "help" "--json"]
                            (assoc base-adapters :probe-fn (constantly (result/ok stub-darwin-unready))))
            r2 (cli/run-cli ["plan" "--backend" "-V" "--json"]
                            (assoc base-adapters :probe-fn (constantly (result/ok stub-darwin-unready))))]
        (is (= 2 (:exit r1)))
        (is (= "plan/unknown-backend" (get-in (json/parse-string (:out r1) true) [:errors 0 :code])))
        (is (= 2 (:exit r2)))))

    (testing "unexpected positional args fail with exit 2 (B11)"
      (let [r (cli/run-cli ["plan" "orbstack-nixos" "--json"]
                           (assoc base-adapters :probe-fn (constantly (result/ok stub-darwin-unready))))]
        (is (= 2 (:exit r)))
        (is (= "cli/unexpected-args" (get-in (json/parse-string (:out r) true) [:errors 0 :code])))))

    (testing "config format: json applies to post-config errors and IOException exits 2 (I3)"
      (let [r-json (cli/run-cli ["plan" "--backend" "docker-desktop"]
                                (assoc base-adapters
                                       :env {"NIX_NSPAWNERY_FORMAT" "json"}
                                       :probe-fn (constantly (result/ok stub-darwin-unready))))
            r-io (cli/run-cli ["observe" "--config" "/tmp/unreadable" "--json"]
                              (assoc base-adapters
                                     :read-file-fn (fn [_] (throw (IOException. "permission denied")))))]
        (is (= 2 (:exit r-json)))
        (is (= "plan/rejected-backend" (get-in (json/parse-string (:out r-json) true) [:errors 0 :code])))
        (is (= 2 (:exit r-io)))
        (is (= "config/io-error" (get-in (json/parse-string (:out r-io) true) [:errors 0 :code])))))

    (testing "plan on ready NixOS host emits local-nixos plan with exit 0 (B3)"
      (let [res (cli/run-cli ["plan" "--json"]
                             (assoc base-adapters :probe-fn (constantly (result/ok stub-linux-ready))))
            parsed (json/parse-string (:out res) true)]
        (is (= 0 (:exit res)))
        (is (= "plan" (:kind parsed)))
        (is (= "local-nixos" (get-in parsed [:backend :id])))))

    (testing "resolve on macOS unready exits 3; observe exits 0; verify maps pass/fail to 0/1"
      (let [obs (cli/run-cli ["observe" "--json"]
                             (assoc base-adapters :probe-fn (constantly (result/ok stub-darwin-unready))))
            res3 (cli/run-cli ["resolve" "--json"]
                              (assoc base-adapters :probe-fn (constantly (result/ok stub-darwin-unready))))
            v-ok (cli/run-cli ["verify" "--json"]
                              (assoc base-adapters
                                     :verify-fn (constantly (result/ok {:passed? true
                                                                        :flake-ref "."
                                                                        :attr "legacyPackages.x86_64-linux.tests.nspawn-chaos-smoke"
                                                                        :elapsed-seconds 5.1
                                                                        :message "ok"}))))
            v-fail (cli/run-cli ["verify" "--json"]
                                (assoc base-adapters
                                       :verify-fn (constantly (result/ok {:passed? false
                                                                          :flake-ref "."
                                                                          :attr "legacyPackages.x86_64-linux.tests.nspawn-chaos-smoke"
                                                                          :elapsed-seconds 0.0
                                                                          :message "unmet"}))))]
        (is (= 0 (:exit obs)))
        (is (= 3 (:exit res3)))
        (is (= 0 (:exit v-ok)))
        (is (= 1 (:exit v-fail)))))))

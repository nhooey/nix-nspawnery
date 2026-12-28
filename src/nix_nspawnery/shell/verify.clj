(ns nix-nspawnery.shell.verify
  "Thin bounded runner checking observable prerequisites and executing the
  opt-in `nspawn-chaos-smoke` NixOS container test derivation via
  `citena.shell.proc` without ever passing `--cores 0`."
  (:require
   [citena.result :as result]
   [clojure.string :as string]
   [nix-nspawnery.reconcile :as reconcile]
   [nix-nspawnery.shell.probe :as probe]))

(defn run-smoke-test
  "Checks observable host prerequisites non-destructively (when `:snapshot` or
  `:probe-fn` is supplied), resolves `nix.linux_system` (`\"auto\"` -> detected
  Linux host or builder system), and executes
  `nix build --no-link <flake-ref>#legacyPackages.<linux-system>.<smoke-attr>`
  with bounded timeout and output limits from `cfg`."
  ([cfg]
   (run-smoke-test cfg {}))
  ([cfg {:keys [snapshot cmd-runner]
         :or {cmd-runner probe/run-bounded-cmd}}]
   (let [snap (or snapshot
                  (let [r (probe/observe-host cfg)]
                    (when (result/ok? r) (:value r))))
         {:keys [flake_ref smoke_attr cores max_jobs]} (:nix cfg)
         {:keys [timeout_seconds max_output_bytes]} (:verify cfg)
         linux-sys (reconcile/resolve-linux-system cfg (or snap {:os :linux :arch "aarch64-linux"}))
         attr (str "legacyPackages." linux-sys "." smoke_attr)
         eval-res (when snap (reconcile/evaluate-capabilities snap))
         failing-prereqs (when eval-res
                           (filterv (complement :satisfied?) (take 3 (:capabilities eval-res))))]
     (if (seq failing-prereqs)
       (result/ok {:passed? false
                   :flake-ref flake_ref
                   :attr attr
                   :elapsed-seconds 0.0
                   :failing-capabilities failing-prereqs
                   :message (str "Host prerequisites not satisfied before smoke test: "
                                 (string/join "; " (map :summary failing-prereqs)))})
       (let [target (str flake_ref "#" attr)
             argv ["nix" "--extra-experimental-features" "nix-command flakes"
                   "build" "--no-link"
                   "--cores" (str cores)
                   "--max-jobs" (str max_jobs)
                   target]
             start-ns (System/nanoTime)
             cmd-res (cmd-runner argv {:timeout-seconds timeout_seconds
                                       :max-output-bytes max_output_bytes})
             elapsed (double (/ (Math/round (/ (double (- (System/nanoTime) start-ns)) 1e7)) 100.0))]
         (if (result/err? cmd-res)
           (result/ok {:passed? false
                       :flake-ref flake_ref
                       :attr attr
                       :elapsed-seconds elapsed
                       :message (:message (first (:errors cmd-res)))})
           (let [{:keys [exit timed-out? exceeded? stderr]} (:value cmd-res)]
             (cond
               timed-out?
               (result/ok {:passed? false
                           :flake-ref flake_ref
                           :attr attr
                           :elapsed-seconds elapsed
                           :message (str "Smoke test timed out after " timeout_seconds "s.")})

               exceeded?
               (result/ok {:passed? false
                           :flake-ref flake_ref
                           :attr attr
                           :elapsed-seconds elapsed
                           :message (str "Smoke test output exceeded max_output_bytes (" max_output_bytes ").")})

               (zero? exit)
               (result/ok {:passed? true
                           :flake-ref flake_ref
                           :attr attr
                           :elapsed-seconds elapsed
                           :message "Sandboxed 2-container chaos smoke test passed."})

               :else
               (let [tail-err (->> (string/split-lines (or stderr ""))
                                   (remove string/blank?)
                                   (take-last 5)
                                   (string/join " | "))]
                 (result/ok {:passed? false
                             :flake-ref flake_ref
                             :attr attr
                             :elapsed-seconds elapsed
                             :message (str "nix build exited " exit
                                           (when-not (string/blank? tail-err) (str ": " tail-err)))}))))))))))

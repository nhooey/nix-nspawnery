#!/usr/bin/env bb

;; Thin workaround wrapper around `markdown-sentence-per-line` from
;; `github:nhooey/document-skills` (see `tools/check-sentence-per-line-canary`).
;; Suppresses only GFM alert marker lines (`> [!WARNING]`, etc.) while keeping
;; all prose lines checked.

(require '[babashka.process :as proc]
         '[clojure.string :as str])

(def ^:private alert-marker-re
  #"^>\s*\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\]\s*$")

(def ^:private finding-re
  #"^(.+):(\d+):(.*)$")

(defn- alert-marker-line?
  [file-path line-num]
  (let [lines (try
                (str/split-lines (slurp file-path))
                (catch Exception _ nil))
        line (when (and lines (<= 1 line-num (count lines)))
               (nth lines (dec line-num)))]
    (boolean (and line (re-matches alert-marker-re line)))))

(defn- handle-findings
  [stdout stderr]
  (let [lines (->> (str/split-lines stdout)
                   (remove str/blank?))
        kept (remove (fn [entry]
                       (when-let [[_ path num-str] (re-matches finding-re entry)]
                         (alert-marker-line? path (parse-long num-str))))
                     lines)]
    (when-not (str/blank? stderr)
      (binding [*out* *err*]
        (print stderr)
        (flush)))
    (if (or (empty? lines) (seq kept))
      (do
        (doseq [entry kept]
          (println entry))
        (System/exit 1))
      (System/exit 0))))

(let [res (proc/process (into ["markdown-sentence-per-line"] *command-line-args*)
                        {:out :string
                         :err :string
                         :check false})
      {:keys [exit out err]} @res]
  (case exit
    0 (System/exit 0)
    1 (handle-findings out err)
    (do
      (print out)
      (binding [*out* *err*]
        (print err)
        (flush))
      (System/exit (if (pos? exit) exit 2)))))

#!/usr/bin/env bb
(ns check-citena-pin-parity
  (:require
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as string]))

(defn- non-blank
  [v]
  (when (and (string? v) (not (string/blank? v)))
    v))

(defn- fail!
  [& lines]
  (binding [*out* *err*]
    (doseq [line lines]
      (println line)))
  (System/exit 1))

(let [[flake-lock-path deps-edn-path deps-lock-path & extra] *command-line-args*]
  (when (seq extra)
    (fail! (str "Usage: check-citena-pin-parity.bb [flake.lock deps.edn deps-lock.json]")))
  (let [flake-lock-path (or flake-lock-path "flake.lock")
        deps-edn-path (or deps-edn-path "deps.edn")
        deps-lock-path (or deps-lock-path "deps-lock.json")
        flake-lock (json/parse-string (slurp flake-lock-path) true)
        root-key (keyword (or (:root flake-lock) "root"))
        citena-input (get-in flake-lock [:nodes root-key :inputs :citena])
        citena-node-key (when (string? citena-input) (keyword citena-input))
        citena-locked (when citena-node-key
                        (get-in flake-lock [:nodes citena-node-key :locked]))
        flake-rev (non-blank (:rev citena-locked))
        flake-nar-hash (non-blank (:narHash citena-locked))
        deps (edn/read-string (slurp deps-edn-path))
        deps-sha (non-blank (get-in deps [:deps 'io.github.nhooey/citena :git/sha]))
        deps-lock (json/parse-string (slurp deps-lock-path) true)
        citena-git-deps (filterv #(= "io.github.nhooey/citena" (:lib %))
                                 (:git-deps deps-lock))
        lock-entry (when (= 1 (count citena-git-deps)) (first citena-git-deps))
        lock-rev (non-blank (:rev lock-entry))
        lock-hash (non-blank (:hash lock-entry))
        errors (cond-> []
                 (nil? flake-rev)
                 (conj (str "Missing `citena` locked rev in " flake-lock-path))

                 (nil? flake-nar-hash)
                 (conj (str "Missing `citena` locked narHash in " flake-lock-path))

                 (nil? deps-sha)
                 (conj (str "Missing `io.github.nhooey/citena` :git/sha in " deps-edn-path))

                 (not= 1 (count citena-git-deps))
                 (conj (str "Expected exactly 1 `io.github.nhooey/citena` git-deps entry in "
                            deps-lock-path ", found " (count citena-git-deps)))

                 (and lock-entry (nil? lock-rev))
                 (conj (str "Missing `io.github.nhooey/citena` rev in " deps-lock-path))

                 (and lock-entry (nil? lock-hash))
                 (conj (str "Missing `io.github.nhooey/citena` hash in " deps-lock-path))

                 (and flake-rev deps-sha (not= flake-rev deps-sha))
                 (conj (str "citena rev mismatch: flake.lock=" flake-rev
                            " != deps.edn=" deps-sha))

                 (and flake-rev lock-rev (not= flake-rev lock-rev))
                 (conj (str "citena rev mismatch: flake.lock=" flake-rev
                            " != deps-lock.json=" lock-rev))

                 (and flake-nar-hash lock-hash (not= flake-nar-hash lock-hash))
                 (conj (str "citena hash mismatch: flake.lock narHash=" flake-nar-hash
                            " != deps-lock.json hash=" lock-hash)))]
    (when (seq errors)
      (apply fail! errors))))

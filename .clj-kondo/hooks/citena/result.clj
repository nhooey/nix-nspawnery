(ns hooks.citena.result
  (:require
   [clj-kondo.hooks-api :as api]))

(defn let-ok
  [{:keys [node]}]
  (let [[_ bindings & body] (:children node)
        binding-children (:children bindings)]
    (if-not (and (some? bindings)
                 (api/vector-node? bindings)
                 (even? (count binding-children)))
      (do
        (api/reg-finding! (assoc (meta (or bindings node))
                                 :message "let-ok requires an even-length binding vector"
                                 :type :syntax))
        {:node (api/token-node nil)})
      (let [pairs (partition 2 binding-children)
            expanded (reduce (fn [acc [lhs rhs]]
                               (if (= :let (api/sexpr lhs))
                                 (api/list-node
                                  (list (api/token-node 'let) rhs acc))
                                 (api/list-node
                                  (list (api/token-node 'let)
                                        (api/vector-node
                                         [lhs (api/list-node (list (api/token-node :value) rhs))])
                                        acc))))
                             (api/list-node (cons (api/token-node 'do) body))
                             (reverse pairs))]
        {:node expanded}))))

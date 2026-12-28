(ns runner
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]))

(defn- discover-test-namespaces
  "The namespaces of the current module's *_test.clj and *_test.cljc files."
  []
  (->> (file-seq (io/file "test"))
       (filter #(re-find #"_test\.cljc?$" (.getName %)))
       (map (fn [f]
              (-> (.getPath f)
                  (str/replace #"^test[/\\]" "")
                  (str/replace #"\.cljc?$" "")
                  (str/replace #"[/\\]" ".")
                  (str/replace "_" "-")
                  symbol)))
       sort))

(defn -main [& _]
  (doseq [ns-sym (discover-test-namespaces)]
    (require ns-sym))
  (let [{:keys [test fail error]} (test/run-all-tests #"pa\..*-test")]
    ;; Finding nothing to run means looking in the wrong place, not success.
    (System/exit (if (and (pos? test) (zero? (+ fail error))) 0 1))))

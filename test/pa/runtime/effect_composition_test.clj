(ns pa.runtime.effect-composition-test
  "An effect never executes another effect: it reports back with an event and a
  handler decides what follows. See the composition rule in pa.runtime.executor."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; A call, with or without a namespace alias. (defmethod execute-effect …) does
;; not match, because there the name is not in call position; nor does
;; execute-effects!, the runtime's own entry point.
(def ^:private call-re #"\((?:[\w.-]+/)?execute-effect\s")

(defn- direct-calls
  "The lines of source that execute an effect directly, as [line-number text]."
  [source]
  (->> (str/split-lines source)
       (map-indexed (fn [i line] [(inc i) (str/trim (str/replace line #";.*" ""))]))
       (filter (fn [[_ line]] (re-find call-re line)))))

(deftest the-check-recognises-a-direct-call
  (is (= [[2 "(executor/execute-effect :session/save params ctx)"]]
         (direct-calls (str "(defmethod executor/execute-effect :a/b [_ params ctx]\n"
                            "  (executor/execute-effect :session/save params ctx) ; no\n"
                            "  ;; (execute-effect :in/a-comment nil nil)\n"
                            "  (executor/execute-effects! effects ctx))")))))

(deftest only-the-runtime-executes-effects
  (testing "dispatch an event instead, and let its handler return the effect"
    (is (= ["src/pa/runtime/executor.clj: (execute-effect effect-type params ctx)))"]
           (for [f     (sort (file-seq (io/file "src")))
                 :when (str/ends-with? (.getName ^java.io.File f) ".clj")
                 [_ line] (direct-calls (slurp f))]
             (str (.getPath ^java.io.File f) ": " line)))
        "the one allowed call is the loop in execute-effects!")))

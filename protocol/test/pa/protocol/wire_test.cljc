(ns pa.protocol.wire-test
  (:require [clojure.test :refer [deftest is testing]]
            [pa.protocol :as protocol]
            [pa.protocol.wire :as wire]))

(def ^:private at #?(:clj (java.time.Instant/parse "2026-12-28T10:00:00.123Z")
                     :cljs (js/Date. "2026-12-28T10:00:00.123Z")))

(defn- round-trip [x] (wire/decode (wire/encode x)))

(deftest every-message-survives
  (doseq [message [(protocol/event {:event/type :input/submitted :text "línea\n“two” 🙂"})
                   (protocol/event {:event/type :notifications/clear})
                   (protocol/event {:event/type :notification/dismiss
                                    :notification/id #uuid "6f1c0b1e-8f8e-4c0e-9a53-3a4a4a4a4a4a"})
                   (protocol/op 1 :client/hello {:protocol/version protocol/version})
                   (protocol/op 2 :client/bye {})
                   (protocol/state {:db/rev 3
                                    :conversation [{:role :tool :content/omitted 5}]
                                    :history/entries [{:history/text "a" :history/timestamp at}]
                                    :settings {:markdown true}
                                    :session/current nil})
                   (protocol/stream :delta "Hel")
                   (protocol/stream :log {:level :info :msg "started" :instant at})
                   (protocol/reply 1 {:commands [{:command "help" :arg-spec {:kind :none}}]})
                   (protocol/failure 1 :protocol/version-mismatch "Update it.")]]
    (is (= message (round-trip message)))))

#?(:clj
   (deftest both-date-types-arrive-as-instants
     (is (= [at at] (round-trip [at (java.util.Date/from at)])))
     (testing "as map keys too, where transit writes them differently"
       (is (= {at 1} (round-trip {at 1}))))
     (testing "to the millisecond"
       (is (= at (round-trip (.plusNanos ^java.time.Instant at 999)))))))

(deftest text-that-is-not-a-message-throws
  (is (thrown? #?(:clj Exception :cljs :default) (wire/decode "{not json"))))

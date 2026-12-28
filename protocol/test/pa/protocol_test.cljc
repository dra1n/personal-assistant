(ns pa.protocol-test
  (:require [clojure.test :refer [deftest is testing]]
            [pa.protocol :as protocol]))

(deftest a-client-may-send-only-what-is-listed
  (is (= #{:input/submitted :notifications/clear :notification/dismiss}
         protocol/client-event-types))
  (doseq [type [:app/quit-requested :user/message :tool/result :command/help
                :session/new-requested :settings/set :extraction/run :no/such-event]]
    (is (nil? (protocol/accept {:msg/kind :event :event/type type :text "x" :content "x"}))
        (str type)))
  (is (nil? (protocol/accept {:msg/kind :op :op/id 1 :op/type :no/such-op}))))

(deftest malformed-messages-are-not-accepted
  (doseq [message [nil 1 "text" [] {}
                   {:msg/kind :state :db/rev 1 :db/value {}}
                   {:event/type :notifications/clear}
                   {:msg/kind :event :event/type :input/submitted}
                   {:msg/kind :event :event/type :input/submitted :text "  \n"}
                   {:msg/kind :event :event/type :input/submitted :text 5}
                   {:msg/kind :event :event/type :notification/dismiss}
                   {:msg/kind :op :op/type :client/bye}
                   {:msg/kind :op :op/id 1 :op/type :client/hello}]]
    (is (nil? (protocol/accept message)) (pr-str message))))

(deftest extra-keys-are-dropped
  (testing "so a client cannot stamp an event, or pass one something internal"
    (is (= {:msg/kind :event :event/type :input/submitted :text "hi"}
           (protocol/accept {:msg/kind :event :event/type :input/submitted :text "hi"
                             :event/id 1 :event/timestamp 2 :done 3})))
    (is (= {:msg/kind :op :op/id 1 :op/type :client/bye}
           (protocol/accept {:msg/kind :op :op/id 1 :op/type :client/bye :quit? true})))))

(deftest what-the-constructors-make-is-accepted
  (doseq [message [(protocol/event {:event/type :input/submitted :text "/help"})
                   (protocol/event {:event/type :notifications/clear})
                   (protocol/event {:event/type :notification/dismiss :notification/id "a"})
                   (protocol/op 1 :client/hello {:protocol/version protocol/version})
                   (protocol/op 2 :client/bye {})]]
    (is (= message (protocol/accept message)))))

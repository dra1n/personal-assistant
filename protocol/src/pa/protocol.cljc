(ns pa.protocol
  "The messages a client and the core exchange. Nothing here knows how they travel;
  pa.protocol.wire turns one into text.

  A client sends
    {:msg/kind :event :event/type … }            something the person did
    {:msg/kind :op :op/id … :op/type … }         a request, answered by a reply
  and the core sends
    {:msg/kind :state :db/rev … :db/value … }    all of the state clients see
    {:msg/kind :stream :stream/id … :stream/value … }
    {:msg/kind :reply :op/id … :op/status … }

  What a client can rely on:

  - It says hello first, and again after every reconnect. The reply has everything
    needed to draw the screen. Nothing is resumed: state is always sent whole, and
    streams (:delta, :log) lose whatever was sent while nobody was listening. A
    finished reply is in the state, so missing part of it being written costs only
    the preview.
  - :db/rev orders the states of one connection. It starts over with the core, so
    it says nothing across a reconnect.
  - What the person typed is sent as it was typed. The core decides whether it is a
    message or a command.
  - Do not show a sent message until it comes back in the state. Conversation
    entries carry no id to match it by, so a client that drew its own copy would
    show it twice."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]))

(def version
  "Raised by any change that an older client or core would misread. Clients are
  released separately from the core, so this is not the app's version."
  1)

;; ---------------------------------------------------------------------------
;; From a client
;;
;; Only what is listed here is accepted, and only with the keys listed. Every
;; other event is the core's own: a client cannot make up a tool result, or end
;; the process.
;; ---------------------------------------------------------------------------

(def ^:private event-keys
  {:input/submitted      [:text]
   :notifications/clear  []
   :notification/dismiss [:notification/id]})

(def ^:private op-keys
  {:client/hello [:protocol/version]
   ;; Quitting on purpose, as opposed to losing the connection.
   :client/bye   []})

(def client-event-types (set (keys event-keys)))
(def op-types (set (keys op-keys)))

(s/def ::text (s/and string? (complement str/blank?)))
(s/def :notification/id some?)
(s/def :protocol/version int?)
(s/def :op/id some?)

(defmulti ^:private event-spec :event/type)
(defmethod event-spec :input/submitted      [_] (s/keys :req-un [::text]))
(defmethod event-spec :notifications/clear  [_] map?)
(defmethod event-spec :notification/dismiss [_] (s/keys :req [:notification/id]))

(defmulti ^:private op-spec :op/type)
(defmethod op-spec :client/hello [_] (s/keys :req [:op/id :protocol/version]))
(defmethod op-spec :client/bye   [_] (s/keys :req [:op/id]))

(defmulti ^:private from-client-spec :msg/kind)
(defmethod from-client-spec :event [_] (s/multi-spec event-spec :event/type))
(defmethod from-client-spec :op    [_] (s/multi-spec op-spec :op/type))

(s/def ::from-client (s/and map? (s/multi-spec from-client-spec :msg/kind)))

(defn accept
  "The message with only the keys it may carry, or nil if a client may not send it."
  [message]
  (when (s/valid? ::from-client message)
    (select-keys message
                 (case (:msg/kind message)
                   :event (into [:msg/kind :event/type] (event-keys (:event/type message)))
                   :op    (into [:msg/kind :op/id :op/type] (op-keys (:op/type message)))))))

(defn event [m]
  {:post [(s/valid? ::from-client %)]}
  (assoc m :msg/kind :event))

(defn op [id type params]
  {:post [(s/valid? ::from-client %)]}
  (assoc params :msg/kind :op :op/id id :op/type type))

;; ---------------------------------------------------------------------------
;; From the core
;; ---------------------------------------------------------------------------

(s/def :db/rev nat-int?)
(s/def :db/value map?)
(s/def :stream/id #{:delta :log})
(s/def :stream/value some?)
(s/def :op/error qualified-keyword?)
(s/def :op/message string?)

(defmulti ^:private reply-spec :op/status)
(defmethod reply-spec :ok    [_] (s/keys :req [:op/id]))
(defmethod reply-spec :error [_] (s/keys :req [:op/id :op/error :op/message]))

(defmulti ^:private from-core-spec :msg/kind)
(defmethod from-core-spec :state  [_] (s/keys :req [:db/rev :db/value]))
(defmethod from-core-spec :stream [_] (s/keys :req [:stream/id :stream/value]))
(defmethod from-core-spec :reply  [_] (s/multi-spec reply-spec :op/status))

(s/def ::from-core (s/and map? (s/multi-spec from-core-spec :msg/kind)))

(defn state
  "db is the state as clients see it."
  [db]
  {:post [(s/valid? ::from-core %)]}
  {:msg/kind :state :db/rev (:db/rev db) :db/value db})

(defn stream [id value]
  {:post [(s/valid? ::from-core %)]}
  {:msg/kind :stream :stream/id id :stream/value value})

(defn reply [id value]
  {:post [(s/valid? ::from-core %)]}
  {:msg/kind :reply :op/id id :op/status :ok :op/value value})

(defn failure
  "error is a keyword for the client's code, message a sentence for the person."
  [id error message]
  {:post [(s/valid? ::from-core %)]}
  {:msg/kind :reply :op/id id :op/status :error :op/error error :op/message message})

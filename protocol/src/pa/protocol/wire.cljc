(ns pa.protocol.wire
  "A message as text and back: transit over JSON. The format is this namespace's
  business alone.

  Dates have one type on each side: Instant on the JVM, js/Date in ClojureScript.
  The core holds both Instants and java.util.Dates, which is what #inst reads as,
  and both arrive as Instants, to the millisecond.

  A ClojureScript client adds com.cognitect/transit-cljs to its own dependencies."
  (:require [cognitect.transit :as transit])
  #?(:clj (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
                   [java.time Instant])))

#?(:clj
   (def ^:private writers
     {:handlers {Instant (transit/write-handler "m"
                                                #(.toEpochMilli ^Instant %)
                                                #(str (.toEpochMilli ^Instant %)))}}))

#?(:clj
   (def ^:private readers
     {:handlers {"m" (transit/read-handler
                      #(Instant/ofEpochMilli (if (string? %) (parse-long %) %)))}}))

(defn encode [message]
  #?(:clj  (let [out (ByteArrayOutputStream.)]
             (transit/write (transit/writer out :json writers) message)
             (.toString out "UTF-8"))
     :cljs (transit/write (transit/writer :json) message)))

(defn decode
  "Throws if text is not a message in this format."
  [text]
  #?(:clj  (transit/read (transit/reader (ByteArrayInputStream. (.getBytes ^String text "UTF-8"))
                                         :json readers))
     :cljs (transit/read (transit/reader :json) text)))

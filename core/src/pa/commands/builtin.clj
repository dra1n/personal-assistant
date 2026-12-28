(ns pa.commands.builtin
  "The built-in slash commands registered at load time, mirroring how tool
  namespaces self-register via reg-tool. Each command is a data spec whose
  :->event builds the runtime event a submitted line turns into
  (pa.commands.handlers); the target-event handlers live in pa.commands.handlers (plus the
  generic :settings/set in pa.runtime.handlers).

  Loaded for its registration side effects — required by pa.system at startup
  and by tests that exercise command dispatch."
  (:require [clojure.string :as str]
            [pa.commands.registry :as registry]))

(registry/reg-command
 {:command     "help"
  :description "List the available slash commands"
  :arg-spec    {:kind :none}
  :->event     (fn [_] {:event/type :command/help})})

(registry/reg-command
 {:command     "memory"
  :description "Append a note to the assistant's permanent memory"
  :arg-spec    {:kind :free-text :required true :placeholder "<text>"}
  :->event     (fn [args] {:event/type :memory/note :text (:text args)})})

(registry/reg-command
 {:command     "markdown"
  :description "Toggle terminal markdown rendering"
  :arg-spec    {:kind       :enum
                :values     ["on" "off"]
                :setting    :markdown}
  :->event     (fn [args] {:event/type :settings/set
                           :key        :markdown
                           :value      (= "on" (:token args))})})

(registry/reg-command
 {:command     "clear"
  :description "Start a fresh conversation context (persisted events are kept)"
  :arg-spec    {:kind :none}
  :->event     (fn [_] {:event/type :conversation/clear})})

(registry/reg-command
 {:command     "save"
  :description "Save this session, or rename it, and keep going"
  :arg-spec    {:kind :free-text :placeholder "[name]"}
  :->event     (fn [args] {:event/type :session/save-requested
                           :name       (not-empty (str/trim (:text args)))})})

(registry/reg-command
 {:command     "load"
  :description "Save this session and continue an earlier one"
  :arg-spec    {:kind        :select
                :placeholder "<session>"}
  :->event     (fn [args] {:event/type :session/load-requested :name (:value args)})})

(registry/reg-command
 {:command     "sessions"
  :description "List saved sessions"
  :arg-spec    {:kind :none}
  :->event     (fn [_] {:event/type :session/list-requested :show? true})})

(registry/reg-command
 {:command     "new"
  :description "Save this session and start a fresh one"
  :arg-spec    {:kind :none}
  :->event     (fn [_] {:event/type :session/new-requested})})

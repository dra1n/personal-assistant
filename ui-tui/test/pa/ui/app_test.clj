(ns pa.ui.app-test
  (:require [charm.components.viewport :as vp]
            [charm.message :as msg]
            [charm.program :as charm]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [pa.commands.builtin]                 ; registers the built-in slash commands
            [pa.ui.app :as app]
            [pa.ui.input.view :as input-view]
            [pa.ui.selector.sources :as sources]
            [pa.ui.selector.state :as selector]
            [pa.ui.view :as view]
            [pa.ui.view.markdown :as markdown]))

(defn- model-with-turns
  "An initialised model sized to a terminal with `n` turns of content, so the
  conversation overflows the viewport."
  [n]
  (let [[m0 _] ((app/init {:db-ch nil :watch-cmd nil :dispatch! identity}))
        [m1 _] (app/update-model m0 {:type :window-size :width 40 :height 30})
        turns  (vec (for [i (range n) role [:user :assistant]]
                      {:role role :content (str (name role) " " i)}))
        [m2 _] (app/update-model m1 {:type :runtime/db-updated :db {:conversation turns}})]
    m2))

(deftest typing-appends-runes-to-input
  (testing "printable characters accumulate in the input buffer"
    (let [[m1 _] (app/update-model {:input ""} (msg/key-press "h"))
          [m2 _] (app/update-model m1 (msg/key-press "i"))]
      (is (= "hi" (:input m2))))))

(deftest space-key-appends-a-space
  (testing "space is a special key, not a runes string"
    (let [[m _] (app/update-model {:input "a"} (msg/key-press :space))]
      (is (= "a " (:input m))))))

(deftest backspace-removes-last-char
  (let [[m _] (app/update-model {:input "abc"} (msg/key-press :backspace))]
    (is (= "ab" (:input m))))
  (testing "backspace on empty buffer is a no-op"
    (let [[m _] (app/update-model {:input ""} (msg/key-press :backspace))]
      (is (= "" (:input m))))))

(deftest modified-chords-do-not-append
  (testing "ctrl/alt chords are not treated as text input"
    (let [[m cmd] (app/update-model {:input "x"} (msg/key-press "c" :ctrl true))]
      (is (= "x" (:input m)) "ctrl+c does not append")
      (is (some? cmd) "ctrl+c yields a command"))
    (let [[m _] (app/update-model {:input "x"} (msg/key-press "a" :alt true))]
      (is (= "x" (:input m)) "alt+a does not append"))))

;; ---------------------------------------------------------------------------
;; ctrl+c shutdown sequence
;;
;; ctrl+c no longer tears the UI down directly: it requests a quit (with the
;; log panel forced open, so the shutdown extraction that request triggers is
;; visible here instead of only in the file log) and waits for db to report
;; :app/quit-ready? before actually issuing charm/quit-cmd. A second ctrl+c
;; is the escape hatch if that never arrives.
;; ---------------------------------------------------------------------------

(deftest ctrl-c-requests-quit-with-panel-open-instead-of-quitting-immediately
  (testing "first ctrl+c opens the log panel, marks :quitting?, and dispatches
            :app/quit-requested rather than returning charm/quit-cmd directly"
    (let [events   (atom [])
          [base _] ((app/init {:db-ch nil :watch-cmd nil :dispatch! #(swap! events conj %)}))
          [m cmd]  (app/update-model base (msg/key-press "c" :ctrl true))]
      (is (true? (:quitting? m)))
      (is (true? (:logs-open? m)))
      (is (= :logs (:focus m)))
      (is (not= charm/quit-cmd cmd) "does not quit yet — extraction hasn't run")
      ((:fn cmd))
      (is (= [{:event/type :app/quit-requested}] @events)))))

(deftest second-ctrl-c-force-quits-without-waiting-on-extraction
  (testing "ctrl+c while already :quitting? is the escape hatch: quit now,
            no further dispatch"
    (let [events   (atom [])
          [base _] ((app/init {:db-ch nil :watch-cmd nil :dispatch! #(swap! events conj %)}))
          quitting (assoc base :quitting? true)
          [m cmd]  (app/update-model quitting (msg/key-press "c" :ctrl true))]
      (is (= quitting m) "model is otherwise untouched")
      (is (= charm/quit-cmd cmd))
      (is (empty? @events)))))

(deftest quit-ready-db-snapshot-quits-the-program
  (testing "once shutdown extraction flips :app/quit-ready?, the next runtime
            snapshot quits the charm program instead of refreshing the view"
    (let [[base _] ((app/init {:db-ch nil :watch-cmd nil :dispatch! identity}))
          [m cmd]  (app/update-model base {:type :runtime/db-updated
                                           :db   {:app/quit-ready? true}})]
      (is (= base m) "nothing left to render — model passes through untouched")
      (is (= charm/quit-cmd cmd)))))

(deftest enter-dispatches-user-message-and-clears-buffer
  (testing "Enter dispatches a trimmed :user/message and clears the input"
    (let [events  (atom [])
          model   {:input "  hello world  " :dispatch! #(swap! events conj %)}
          [m cmd] (app/update-model model (msg/key-press :enter))]
      (is (= "" (:input m)) "buffer cleared")
      (is (some? cmd) "a dispatch command is returned")
      ((:fn cmd))  ; run the command's side effect
      (is (= [{:event/type :user/message :content "hello world"}] @events)))))

(deftest enter-on-blank-input-is-a-no-op
  (testing "blank/whitespace input is neither dispatched nor cleared oddly"
    (let [events  (atom [])
          [m cmd] (app/update-model {:input "   " :dispatch! #(swap! events conj %)}
                                    (msg/key-press :enter))]
      (is (nil? cmd))
      (is (empty? @events))
      (is (= "   " (:input m))))))

;; ---------------------------------------------------------------------------
;; Slash-command dispatch branch
;; ---------------------------------------------------------------------------

(defn- dispatched
  "Submit `text` via Enter and return the vector of events the returned charm
  command dispatches (running its side effect)."
  [text]
  (let [events  (atom [])
        [m cmd] (app/update-model {:input text :dispatch! #(swap! events conj %)}
                                  (msg/key-press :enter))]
    (when cmd ((:fn cmd)))
    {:model m :events @events}))

(deftest enter-recognised-command-dispatches-command-event-not-user-message
  (testing "/markdown on dispatches :settings/set and bypasses :user/message + the LLM"
    (let [{:keys [model events]} (dispatched "/markdown on")]
      (is (= "" (:input model)) "buffer cleared")
      (is (not (:streaming-open? model)) "no assistant stream opened for a command")
      (is (= [{:event/type :settings/set :key :markdown :value true}] events))))
  (testing "/markdown off flips the value"
    (is (= [{:event/type :settings/set :key :markdown :value false}]
           (:events (dispatched "/markdown off")))))
  (testing "/help (with a trailing space, past the selector's name phase) dispatches :command/help"
    (is (= [{:event/type :command/help}] (:events (dispatched "/help "))))))

(deftest enter-bad-enum-arg-surfaces-error-never-the-llm
  (testing "/markdown bogus dispatches :command/rejected, not :user/message"
    (let [{:keys [events]} (dispatched "/markdown bogus")]
      (is (= 1 (count events)))
      (is (= :command/rejected (:event/type (first events))))
      (is (= :unknown-value (:reason (first events))))
      (is (not-any? #(= :user/message (:event/type %)) events)))))

(deftest enter-unknown-command-surfaces-error-never-the-llm
  (testing "/nonsense dispatches :command/rejected with :unknown-command, never :user/message"
    (let [{:keys [events]} (dispatched "/nonsense foo")]
      (is (= :command/rejected (:event/type (first events))))
      (is (= :unknown-command (:reason (first events))))
      (is (not-any? #(= :user/message (:event/type %)) events)))))

(deftest enter-non-command-lines-still-dispatch-user-message
  (testing "a mid-line slash and slash-space are ordinary messages (regression)"
    ;; A bare '/' is not here — it opens the selector (see the selector tests);
    ;; these are lines the selector never claims (they leave the name phase).
    (doseq [text ["what is /memory about" "/ spaced"]]
      (let [{:keys [events]} (dispatched text)]
        (is (= :user/message (:event/type (first events)))
            (str (pr-str text) " → :user/message"))
        (is (= text (:content (first events))))))))

;; ---------------------------------------------------------------------------
;; Command selector overlay (via update-model + the selector state machine)
;; ---------------------------------------------------------------------------

(defn- fresh
  "A freshly initialised model (with :selector seeded and commands registered)."
  []
  (first ((app/init {:db-ch nil :watch-cmd nil :dispatch! identity}))))

(defn- type-str
  "Drive `model` through update-model one printable character at a time."
  [model s]
  (reduce (fn [m ch] (first (app/update-model m (msg/key-press (str ch))))) model s))

;; The overlay is driven by whichever source the buffer invokes — commands
;; here, mentions in the @-tests below.
(defn- sel-open? [m] (selector/open? (sources/active m) (:selector m) (:input m)))
(defn- match-names [m] (mapv (comp :command :value) (selector/matches (sources/active m) (:input m))))
(defn- highlighted-name [m]
  (:command (:value (selector/highlighted (sources/active m) (:selector m) (:input m)))))

(deftest selector-opens-on-slash-and-filters-by-prefix
  (let [m1 (type-str (fresh) "/")]
    (testing "typing / opens the overlay listing all registered commands"
      (is (sel-open? m1))
      (is (= ["clear" "help" "load" "markdown" "memory" "new" "save" "sessions"] (match-names m1))))
    (testing "/mar filters to markdown"
      (is (= ["markdown"] (match-names (type-str m1 "mar")))))))

(deftest selector-arrows-move-highlight-with-wraparound
  (let [m    (type-str (fresh) "/m")                 ; markdown, memory
        down (first (app/update-model m (msg/key-press :down)))
        up   (first (app/update-model m (msg/key-press :up)))]
    (is (= "markdown" (highlighted-name m)))
    (is (= "memory" (highlighted-name down)) "↓ moves the highlight")
    (is (= "memory" (highlighted-name up)) "↑ wraps to the last match")
    (is (= "/m" (:input down)) "arrows drive the overlay, not the buffer")))

(deftest selector-enter-and-tab-complete-into-the-buffer
  (doseq [key [:enter :tab]]
    (let [m        (type-str (fresh) "/mar")
          [done c] (app/update-model m (msg/key-press key))]
      (is (= "/markdown " (:input done)) (str (name key) " completes the highlighted command"))
      (is (nil? c) "completion dispatches nothing")
      (is (not (sel-open? done)) "the overlay closes once completed"))))

(deftest completing-load-opens-the-session-picker
  (let [press   (fn [m k] (first (app/update-model m (msg/key-press k))))
        picking (-> (fresh)
                    (assoc :db {:sessions/saved [{:session/dir "/e/2026-09-05T10-00-newer"}
                                                 {:session/dir "/e/2026-09-04T10-00-older"}]})
                    (type-str "/")
                    (press :down) (press :down)          ; clear, help, load
                    (press :enter))]
    (is (= "/load " (:input picking)))
    (is (sel-open? picking))
    (is (= 0 (get-in picking [:selector :selector/index]))
        "the picker starts at the newest, not at the command list's highlight")
    (let [picked (-> picking (press :down) (press :enter))]
      (is (= "/load 2026-09-04T10-00-older " (:input picked)))
      (is (not (sel-open? picked)) "so the next Enter submits"))))

(deftest selector-esc-dismisses-without-touching-the-buffer
  (let [m             (type-str (fresh) "/mar")
        [dismissed _] (app/update-model m (msg/key-press :escape))]
    (is (sel-open? m) "precondition: open")
    (is (not (sel-open? dismissed)) "Esc dismisses the overlay")
    (is (= "/mar" (:input dismissed)) "the buffer is untouched")))

(deftest selector-closes-when-the-slash-is-deleted
  (let [m  (type-str (fresh) "/m")
        m1 (first (app/update-model m (msg/key-press :backspace)))    ; "/"
        m2 (first (app/update-model m1 (msg/key-press :backspace)))]  ; ""
    (is (sel-open? m1) "still open at the bare slash")
    (is (not (sel-open? m2)) "deleting the leading / closes the overlay")
    (is (= "" (:input m2)))))

(deftest selector-never-opens-for-a-normal-line
  (testing "a non-slash line never opens the overlay (regression)"
    (is (not (sel-open? (type-str (fresh) "hello"))))))

(deftest selector-arrows-take-priority-over-history-navigation
  (testing "while the overlay is open ↑ moves the highlight, not command history"
    (let [m      (-> (fresh)
                     (assoc :db {:history/entries [{:history/text "old message"}]})
                     (type-str "/m"))
          [up _] (app/update-model m (msg/key-press :up))]
      (is (= "/m" (:input up)) "the buffer was not replaced by a history entry")
      (is (sel-open? up)))))

;; ---------------------------------------------------------------------------
;; Enum ghost placeholder (pure derivation from model + registry)
;; ---------------------------------------------------------------------------

(deftest enum-ghost-tracks-the-current-setting
  (testing "an :enum command awaiting its token shows the current value as a ghost"
    (is (= "on"  (input-view/enum-ghost {:input "/markdown " :db {:settings {:markdown true}}})))
    (is (= "off" (input-view/enum-ghost {:input "/markdown " :db {:settings {:markdown false}}})))
    (is (= "off" (input-view/enum-ghost {:input "/markdown " :db {}})) "nil setting → off"))
  (testing "no ghost until the trailing space, once a token is typed, or for non-enum commands"
    (is (nil? (input-view/enum-ghost {:input "/markdown" :db {:settings {:markdown true}}})))
    (is (nil? (input-view/enum-ghost {:input "/markdown on" :db {:settings {:markdown true}}})))
    (is (nil? (input-view/enum-ghost {:input "/memory " :db {}})))))

;; ---------------------------------------------------------------------------
;; Readline-style editing (charm text-input component)
;; ---------------------------------------------------------------------------

(deftest left-arrow-moves-cursor-and-inserts-mid-string
  (testing "←←, then typing, inserts at the cursor instead of appending"
    (let [[m1 _] (app/update-model {:input "helo"} (msg/key-press :left))
          [m2 _] (app/update-model m1 (msg/key-press "l"))]
      (is (= 3 (:cursor m1)) "cursor moved back one")
      (is (= "hello" (:input m2)) "char inserted at the cursor")
      (is (= 4 (:cursor m2)) "cursor advanced past the insertion"))))

(deftest ctrl-a-and-ctrl-e-jump-to-line-ends
  (let [[at-start _] (app/update-model {:input "hello"} (msg/key-press "a" :ctrl true))
        [at-end _]   (app/update-model at-start (msg/key-press "e" :ctrl true))]
    (is (= 0 (:cursor at-start)) "ctrl+a jumps to the start")
    (is (= 5 (:cursor at-end)) "ctrl+e jumps back to the end")))

(deftest ctrl-w-kills-the-previous-word
  (let [[m _] (app/update-model {:input "git commit now"} (msg/key-press "w" :ctrl true))]
    (is (= "git commit " (:input m)) "last word killed")))

(deftest ctrl-k-and-ctrl-u-kill-to-line-ends
  (let [mid    (first (app/update-model {:input "keep-drop"}
                                        (msg/key-press "a" :ctrl true)))
        mid    (reduce (fn [m _] (first (app/update-model m (msg/key-press :right))))
                       mid (range 5))
        [k _]  (app/update-model mid (msg/key-press "k" :ctrl true))
        [u _]  (app/update-model mid (msg/key-press "u" :ctrl true))]
    (is (= 5 (:cursor mid)) "precondition: cursor after 'keep-'")
    (is (= "keep-" (:input k)) "ctrl+k kills to the end")
    (is (= "drop" (:input u)) "ctrl+u kills to the start")))

(deftest delete-forward-removes-char-under-cursor
  (let [at-start (first (app/update-model {:input "abc"} (msg/key-press "a" :ctrl true)))
        [m _]    (app/update-model at-start (msg/key-press :delete))]
    (is (= "bc" (:input m)) "delete removes the char at the cursor")))

(deftest cursor-movement-preserves-history-navigation
  (testing "moving the cursor inside a recalled entry keeps nav active; editing exits it"
    (let [model  {:input "" :nav/index nil :nav/draft "" :focus :input
                  :db {:history/entries [{:history/text "git status"}]}}
          [m1 _] (app/update-model model (msg/key-press :up))
          [m2 _] (app/update-model m1 (msg/key-press :left))
          [m3 _] (app/update-model m2 (msg/key-press "!"))]
      (is (= "git status" (:input m1)) "↑ recalls the entry")
      (is (some? (:nav/index m2)) "cursor movement alone keeps navigation")
      (is (= "git statu!s" (:input m3)) "typing inserts at the cursor")
      (is (nil? (:nav/index m3)) "an edit exits navigation"))))

(deftest db-update-preserves-input-buffer
  (testing "an incoming runtime snapshot does not clobber in-progress typing"
    (let [model  {:input "half-typed" :db-ch nil :db {}}
          [m _]  (app/update-model model {:type :runtime/db-updated :db {:conversation [:x]}})]
      (is (= "half-typed" (:input m)))
      (is (= {:conversation [:x]} (:db m))))))

;; ---------------------------------------------------------------------------
;; Streaming
;; ---------------------------------------------------------------------------

(deftest llm-delta-grows-the-streaming-buffer
  (testing ":llm/delta accumulates into :streaming while the stream is open"
    (let [m0     {:streaming "" :streaming-open? true :delta-ch nil :db {} :width 40}
          [m1 c] (app/update-model m0 {:type :llm/delta :delta "Hel"})
          [m2 _] (app/update-model m1 {:type :llm/delta :delta "lo"})]
      (is (= "Hello" (:streaming m2)))
      (is (some? c) "watch-delta-cmd rescheduled"))))

(deftest db-update-clears-the-streaming-buffer
  (testing "a committed snapshot clears the in-progress stream"
    (let [[m _] (app/update-model
                 {:streaming "partial reply" :streaming-open? true :db-ch nil :db {} :width 40}
                 {:type :runtime/db-updated
                  :db {:conversation [{:role :assistant :content "partial reply"}]}})]
      (is (= "" (:streaming m))))))

(deftest deltas-after-commit-do-not-resurrect-a-ghost-turn
  (testing "a straggler delta arriving after the assistant turn commits is dropped"
    (let [open   {:streaming "" :streaming-open? true :db {} :width 40 :delta-ch nil :db-ch nil}
          [m1 _] (app/update-model open {:type :llm/delta :delta "Hello there"})
          [m2 _] (app/update-model m1 {:type :runtime/db-updated
                                       :db {:conversation [{:role :user :content "hi"}
                                                           {:role :assistant :content "Hello there"}]}})
          [m3 _] (app/update-model m2 {:type :llm/delta :delta " there"})]
      (is (= "Hello there" (:streaming m1)) "deltas accumulate while open")
      (is (= "" (:streaming m2)) "the commit clears the buffer")
      (is (false? (:streaming-open? m2)) "the commit closes the stream")
      (is (= "" (:streaming m3)) "the straggler does not re-grow a ghost turn"))))

(deftest tool-call-turn-keeps-the-stream-open
  (testing "an assistant tool-call turn is an intermediate hop, not a commit"
    (let [open   {:streaming "commentary" :streaming-open? true :db {} :width 40
                  :delta-ch nil :db-ch nil}
          [m1 _] (app/update-model open
                                   {:type :runtime/db-updated
                                    :db {:conversation
                                         [{:role :user :content "hi"}
                                          {:role :assistant :content ""
                                           :tool-calls [{:id "c1" :name :fs/read-file
                                                         :arguments {:path "a.txt"}}]}]}})
          [m2 _] (app/update-model m1 {:type :llm/delta :delta "Done!"})]
      (is (true? (:streaming-open? m1)) "the stream stays open through the hop")
      (is (= "" (:streaming m1)) "the preview clears — its text committed with the turn")
      (is (= "Done!" (:streaming m2)) "the follow-up response still streams live"))))

(deftest non-conversation-db-update-preserves-stream-preview
  (testing "a snapshot that didn't touch the conversation keeps the live preview"
    (let [conv  [{:role :user :content "hi"}]
          m0    {:streaming "partial reply" :streaming-open? true
                 :db {:conversation conv} :db-ch nil :width 40}
          [m _] (app/update-model m0
                                  {:type :runtime/db-updated
                                   :db {:conversation conv
                                        :notifications/pending [{:id "n1" :type :reminder
                                                            :payload {:text "stretch"}}]}})]
      (is (= "partial reply" (:streaming m))
          "a reminder firing mid-stream does not wipe the preview"))))

(deftest user-turn-commit-keeps-the-stream-open
  (testing "committing the user turn leaves the stream open for the assistant's deltas"
    (let [open   {:streaming "" :streaming-open? true :db {} :width 40 :delta-ch nil :db-ch nil}
          [m1 _] (app/update-model open {:type :runtime/db-updated
                                         :db {:conversation [{:role :user :content "hi"}]}})
          [m2 _] (app/update-model m1 {:type :llm/delta :delta "Hi!"})]
      (is (true? (:streaming-open? m1)) "a user-turn commit does not close the stream")
      (is (= "Hi!" (:streaming m2)) "subsequent deltas are still accepted"))))

;; ---------------------------------------------------------------------------
;; Conversation viewport
;; ---------------------------------------------------------------------------

(deftest new-turns-pin-conversation-to-bottom
  (testing "after a db update the viewport shows the latest turns"
    (is (vp/viewport-at-bottom? (:viewport (model-with-turns 20))))))

(deftest frame-fills-the-terminal-height
  (testing "the rendered frame is always exactly the terminal height (fluid layout)"
    ;; model-with-turns sizes the terminal to 40×30.
    (doseq [[label n] [["empty" 0] ["sparse" 1] ["overflowing" 30]]]
      (let [m (model-with-turns n)]
        (is (= 30 (count (str/split-lines (view/view m))))
            (str label " conversation fills the terminal height, input pinned"))))))

(deftest typing-does-not-scroll-the-viewport
  (testing "j/k go to the input buffer, not the viewport (no keymap conflict)"
    (let [m      (model-with-turns 20)
          [m' _] (app/update-model m (msg/key-press "j"))]
      (is (= "j" (:input m')) "j is typed, not consumed as a scroll key")
      (is (= (get-in m [:viewport :y-offset]) (get-in m' [:viewport :y-offset]))
          "viewport offset unchanged by typing"))))

;; ---------------------------------------------------------------------------
;; Log panel
;; ---------------------------------------------------------------------------

(deftest log-appended-buffers-entries
  (testing ":log/appended conj's the entry and reschedules the watch command"
    (let [[m cmd] (app/update-model {:logs [] :log-ch nil}
                                    {:type :log/appended
                                     :entry {:level :info :msg "hello"}})]
      (is (= [{:level :info :msg "hello"}] (:logs m)))
      (is (some? cmd) "watch-log-cmd rescheduled"))))

(deftest log-buffer-is-bounded
  (testing "the ring buffer keeps only the most recent entries"
    (let [m (reduce (fn [model i]
                      (first (app/update-model model
                                               {:type :log/appended
                                                :entry {:level :info :msg (str "m" i)}})))
                    {:logs [] :log-ch nil}
                    (range 250))]
      (is (= 200 (count (:logs m))) "capped at log-buffer-size")
      (is (= "m249" (:msg (last (:logs m)))) "newest retained")
      (is (= "m50" (:msg (first (:logs m)))) "oldest dropped"))))

(deftest ctrl-l-toggles-log-panel-and-focus
  (testing "Ctrl+L flips the panel, resizes the conversation, and moves focus"
    (let [m0       (model-with-turns 20)
          h0       (get-in m0 [:viewport :height])
          [m1 _]   (app/update-model m0 (msg/key-press "l" :ctrl true))
          [m2 _]   (app/update-model m1 (msg/key-press "l" :ctrl true))]
      (is (true? (:logs-open? m1)))
      (is (= :logs (:focus m1)) "opening focuses the log panel")
      (is (< (get-in m1 [:viewport :height]) h0) "expanded panel shrinks the conversation")
      (is (false? (:logs-open? m2)))
      (is (= :input (:focus m2)) "closing returns focus to the input")
      (is (= h0 (get-in m2 [:viewport :height])) "collapsing restores the height"))))

(deftest tab-cycles-focus-across-regions
  (testing "while collapsed Tab cycles input ↔ conversation"
    (let [m0     (model-with-turns 20)
          [m1 _] (app/update-model m0 (msg/key-press :tab))
          [m2 _] (app/update-model m1 (msg/key-press :tab))]
      (is (= :conversation (:focus m1)) "Tab moves from input to conversation")
      (is (= :input (:focus m2)) "Tab wraps back to input")))
  (testing "while expanded Tab cycles input → conversation → logs → input"
    (let [open   (first (app/update-model (model-with-turns 20) (msg/key-press "l" :ctrl true)))]
      (is (= :logs (:focus open)) "precondition: opening focuses logs")
      (let [[m1 _] (app/update-model open (msg/key-press :tab))
            [m2 _] (app/update-model m1 (msg/key-press :tab))
            [m3 _] (app/update-model m2 (msg/key-press :tab))]
        (is (= :input (:focus m1)) "logs → input")
        (is (= :conversation (:focus m2)) "input → conversation")
        (is (= :logs (:focus m3)) "conversation → logs")))))

(deftest tab-skips-the-empty-conversation
  (testing "while empty the conversation is not a focus target"
    (let [empty-model (first (app/update-model (model-with-turns 0)
                                               {:type :runtime/db-updated :db {:conversation []}}))]
      (is (true? (view/conversation-empty? empty-model)) "precondition: empty")
      (testing "logs closed: Tab stays on input (only focusable region)"
        (is (= :input (:focus (first (app/update-model empty-model (msg/key-press :tab)))))))
      (testing "logs open: Tab cycles input ↔ logs, skipping the empty conversation"
        (let [open   (first (app/update-model empty-model (msg/key-press "l" :ctrl true)))
              [m1 _] (app/update-model open (msg/key-press :tab))
              [m2 _] (app/update-model m1 (msg/key-press :tab))]
          (is (= :input (:focus m1)) "logs → input")
          (is (= :logs (:focus m2)) "input → logs, conversation skipped"))))))

(deftest escape-returns-focus-to-the-input
  (testing "Esc snaps focus back to the input from any region"
    (let [conv (first (app/update-model (model-with-turns 5) (msg/key-press :tab)))]
      (is (= :conversation (:focus conv)) "precondition: conversation focused")
      (is (= :input (:focus (first (app/update-model conv (msg/key-press :escape)))))))
    (let [logs (first (app/update-model (model-with-turns 5) (msg/key-press "l" :ctrl true)))]
      (is (= :logs (:focus logs)) "precondition: logs focused")
      (is (= :input (:focus (first (app/update-model logs (msg/key-press :escape)))))))))

(deftest typing-returns-focus-to-the-input
  (testing "interacting with the input from another region snaps focus back"
    (doseq [[region focus-model]
            [["logs"         (first (app/update-model (model-with-turns 5) (msg/key-press "l" :ctrl true)))]
             ["conversation" (first (app/update-model (model-with-turns 5) (msg/key-press :tab)))]]]
      (doseq [[label key] [["a printable char" (msg/key-press "x")]
                           ["space"            (msg/key-press :space)]
                           ["backspace"        (msg/key-press :backspace)]
                           ["enter"            (msg/key-press :enter)]]]
        (let [[m _] (app/update-model focus-model key)]
          (is (= :input (:focus m)) (str label " from " region " returns focus to the input")))))))

(deftest arrow-keys-scroll-only-the-focused-region
  (let [base (reduce (fn [model i]
                       (first (app/update-model model
                                                {:type :log/appended
                                                 :entry {:level :debug :msg (str "line " i)}})))
                     (model-with-turns 20) (range 40))]
    (testing "input focused: arrows scroll nothing (the conversation tails live)"
      (let [[m _] (app/update-model base (msg/key-press :up))]
        (is (= :input (:focus base)) "precondition: input focused")
        (is (= (get-in base [:viewport :y-offset]) (get-in m [:viewport :y-offset]))
            "conversation offset unchanged while typing-focused")))
    (testing "conversation focused: Up scrolls the conversation up one line"
      (let [conv      (first (app/update-model base (msg/key-press :tab)))   ; focus :conversation
            [m _]     (app/update-model conv (msg/key-press :up))]
        (is (= :conversation (:focus conv)))
        (is (= (dec (get-in conv [:viewport :y-offset])) (get-in m [:viewport :y-offset])))))
    (testing "logs focused: Up scrolls the log viewport, not the conversation"
      (let [open  (first (app/update-model base (msg/key-press "l" :ctrl true)))   ; focus :logs
            [m _] (app/update-model open (msg/key-press :up))]
        (is (= :logs (:focus open)))
        (is (= (dec (get-in open [:log-viewport :y-offset])) (get-in m [:log-viewport :y-offset]))
            "log viewport scrolls up one line")
        (is (= (get-in open [:viewport :y-offset]) (get-in m [:viewport :y-offset]))
            "the unfocused conversation viewport is untouched")))))

(defn- model-with-history
  "A minimal model with a history vector in :db."
  [& texts]
  {:input "" :nav/index nil :nav/draft ""
   :focus :input
   :db {:history/entries (mapv #(hash-map :history/text %) texts)}})

(deftest up-arrow-in-input-focus-navigates-history
  (testing "↑ while input focused steps back through history"
    (let [model       (model-with-history "git status" "git diff")
          [m1 _]      (app/update-model model (msg/key-press :up))
          [m2 _]      (app/update-model m1 (msg/key-press :up))]
      (is (= "git diff" (:input m1)) "first ↑ shows most recent entry")
      (is (= "git status" (:input m2)) "second ↑ steps to older entry"))))

(deftest down-arrow-in-input-focus-restores-draft
  (testing "↓ after navigating back eventually restores the original draft"
    (let [model  (assoc (model-with-history "git status") :input "my draft")
          [m1 _] (app/update-model model (msg/key-press :up))
          [m2 _] (app/update-model m1 (msg/key-press :down))]
      (is (= "git status" (:input m1)) "↑ shows history entry")
      (is (= "my draft" (:input m2)) "↓ restores draft"))))

(deftest typing-while-navigating-exits-and-appends
  (testing "printable char during history navigation exits navigation and appends to the displayed entry"
    (let [model  (assoc (model-with-history "git status") :input "gi")
          [m1 _] (app/update-model model (msg/key-press :up))
          [m2 _] (app/update-model m1 (msg/key-press "!"))]
      (is (= "git status" (:input m1)) "navigating — shows history")
      (is (= "git status!" (:input m2)) "exited navigation, history entry + char")
      (is (nil? (:nav/index m2)) "nav index cleared"))))

(deftest enter-resets-navigation-state
  (testing "submitting resets nav/index and nav/draft"
    (let [events (atom [])
          model  (assoc (model-with-history "git status")
                        :input "hello" :dispatch! #(swap! events conj %))
          [m1 _] (app/update-model model (msg/key-press :up))
          [m2 _] (app/update-model (assoc m1 :input "send me") (msg/key-press :enter))]
      (is (some? (:nav/index m1)) "precondition: navigating")
      (is (nil? (:nav/index m2)) "nav index cleared after Enter")
      (is (= "" (:nav/draft m2)) "nav draft cleared after Enter"))))

(deftest focused-conversation-holds-position-against-new-turns
  (testing "scrolled up + focused, a new committed turn does not yank to the bottom"
    (let [conv     (first (app/update-model (model-with-turns 20) (msg/key-press :tab)))
          scrolled (first (app/update-model conv (msg/key-press :up)))
          off      (get-in scrolled [:viewport :y-offset])
          turns    (vec (for [i (range 21) role [:user :assistant]]
                          {:role role :content (str (name role) " " i)}))
          [m _]    (app/update-model scrolled {:type :runtime/db-updated :db {:conversation turns}})]
      (is (= :conversation (:focus scrolled)) "precondition: conversation focused & scrolled up")
      (is (false? (vp/viewport-at-bottom? (:viewport scrolled))))
      (is (= off (get-in m [:viewport :y-offset])) "position held, not pinned to bottom"))))

;; ---------------------------------------------------------------------------
;; Notifications
;; ---------------------------------------------------------------------------

(deftest ctrl-x-dismisses-pending-notifications
  (testing "^X dispatches :notifications/clear when the banner is showing"
    (let [events  (atom [])
          model   {:db {:notifications/pending [{:id "n1" :type :reminder :payload {:text "x"}}]}
                   :dispatch! #(swap! events conj %)}
          [m cmd] (app/update-model model (msg/key-press "x" :ctrl true))]
      (is (= model m) "the model itself is untouched — clearing flows back via the db subscription")
      (is (some? cmd))
      ((:fn cmd))
      (is (= [{:event/type :notifications/clear}] @events))))
  (testing "^X with nothing pending is a no-op"
    (let [[_ cmd] (app/update-model {:db {}} (msg/key-press "x" :ctrl true))]
      (is (nil? cmd)))))

;; ---------------------------------------------------------------------------
;; Multiline input — paste, Alt+Enter, submit, regressions
;; ---------------------------------------------------------------------------

(deftest paste-accumulates-content-with-newlines
  (testing "characters and :enter events between :paste-start and :paste-end build up the buffer"
    (let [events  (atom [])
          m0      {:input "" :pasting? false :dispatch! #(swap! events conj %)}
          [m1 _]  (app/update-model m0 (msg/key-press :paste-start))
          [m2 _]  (app/update-model m1 (msg/key-press "H"))
          [m3 _]  (app/update-model m2 (msg/key-press "i"))
          [m4 _]  (app/update-model m3 (msg/key-press :enter))   ; \n arriving as :enter in paste
          [m5 _]  (app/update-model m4 (msg/key-press "w"))
          [m6 _]  (app/update-model m5 (msg/key-press :paste-end))]
      (is (true?  (:pasting? m1))  ":paste-start sets pasting? flag")
      (is (false? (:pasting? m6))  ":paste-end clears pasting? flag")
      (is (= "Hi\nw" (:input m6))  "multiline content accumulated verbatim")
      (is (empty? @events)         "no :user/message dispatched during paste"))))

(deftest paste-suppresses-tab-focus-cycle
  (testing "Tab during paste appends \\t instead of cycling focus"
    (let [[m1 _] (app/update-model {:input "" :pasting? false :focus :input} (msg/key-press :paste-start))
          [m2 _] (app/update-model m1 (msg/key-press :tab))]
      (is (= "\t" (:input m2))   "Tab appended as literal character")
      (is (= :input (:focus m2)) "focus not changed by Tab during paste"))))

(deftest alt-enter-inserts-newline-without-submitting
  (testing "Alt+Enter (Option+Return on macOS) inserts \\n without dispatching a :user/message"
    (let [events  (atom [])
          model   {:input "line one" :dispatch! #(swap! events conj %)}
          [m cmd] (app/update-model model (msg/key-press "\r" :alt true))]
      (is (= "line one\n" (:input m)) "\\n appended to buffer")
      (is (nil? cmd)                  "no command returned")
      (is (empty? @events)            "no :user/message dispatched"))))

(deftest enter-on-multiline-buffer-dispatches-full-text
  (testing "Enter on a buffer with embedded \\n dispatches the whole text as one :user/message"
    (let [events  (atom [])
          model   {:input "line one\nline two" :dispatch! #(swap! events conj %)}
          [m cmd] (app/update-model model (msg/key-press :enter))]
      (is (= "" (:input m)) "buffer cleared after submit")
      (is (some? cmd))
      ((:fn cmd))
      (is (= [{:event/type :user/message :content "line one\nline two"}] @events)
          "full multiline text dispatched as a single event"))))

(deftest single-line-enter-submit-regression
  (testing "single-line Enter submit path is unchanged after multiline changes"
    (let [events  (atom [])
          [m cmd] (app/update-model {:input "hello" :dispatch! #(swap! events conj %)}
                                    (msg/key-press :enter))]
      (is (= "" (:input m)))
      ((:fn cmd))
      (is (= [{:event/type :user/message :content "hello"}] @events)))))

(deftest history-navigation-regression-after-multiline
  (testing "↑/↓ history navigation works correctly after multiline infrastructure is in place"
    (let [model  (assoc (model-with-history "git status" "git diff") :pasting? false)
          [m1 _] (app/update-model model (msg/key-press :up))
          [m2 _] (app/update-model m1    (msg/key-press :up))
          [m3 _] (app/update-model m2    (msg/key-press :down))]
      (is (= "git diff"   (:input m1)) "first ↑ shows most recent entry")
      (is (= "git status" (:input m2)) "second ↑ shows older entry")
      (is (= "git diff"   (:input m3)) "↓ steps forward through history"))))

;; ---------------------------------------------------------------------------
;; Markdown render caching (Phase 8) — refresh-conversation caches the rendered
;; committed block, so markdown is not re-parsed on every :llm/delta.
;; ---------------------------------------------------------------------------

(def ^:private refresh #'app/refresh-conversation)

(defn- md-model [md? streaming]
  {:width 40 :height 30 :streaming streaming :streaming-open? true
   :db {:conversation [{:role :assistant :content "# T\n\n**bold** and `code`"}]
        :settings {:markdown md?}}})

(defn- counting-render [f]
  (let [n (atom 0) orig markdown/render]
    (with-redefs [markdown/render (fn [& a] (swap! n inc) (apply orig a))]
      (f))
    @n))

(deftest markdown-committed-block-cached-across-deltas
  (testing "the committed block is rendered once, not once per streamed delta"
    (is (= 1 (counting-render
              (fn []
                (let [m0 (refresh (md-model true ""))]
                  (reduce (fn [m i] (refresh (assoc m :streaming (str "tok" i))))
                          m0 (range 30)))))))))

(deftest markdown-cache-invalidates-on-resize
  (testing "a width change (terminal resize) re-renders the committed block"
    (is (= 2 (counting-render
              (fn []
                (let [m0 (refresh (md-model true ""))]
                  (refresh (assoc m0 :width 30)))))))))

(deftest markdown-cache-invalidates-on-toggle
  (testing "toggling :markdown invalidates: on renders, off skips, on re-renders"
    (is (= 2 (counting-render
              (fn []
                (let [m0 (refresh (md-model true ""))
                      m1 (refresh (assoc-in m0 [:db :settings :markdown] false))]
                  (refresh (assoc-in m1 [:db :settings :markdown] true)))))))))


;; ---------------------------------------------------------------------------
;; @-mention overlay — the same machine as the / selector, over resources
;; ---------------------------------------------------------------------------

(def ^:private test-resources
  [{:server :everything :uri "demo://resource/static/document/architecture.md"
    :name "architecture.md" :mime-type "text/markdown" :description "architecture"}
   {:server :everything :uri "demo://notes" :name "notes" :mime-type "text/plain"}])

(defn- mention-model []
  (first ((app/init {:db-ch nil :watch-cmd nil :dispatch! identity
                     :resources test-resources}))))

(deftest mention-overlay-opens-on-at-and-filters
  (let [m (type-str (mention-model) "read @arch")]
    (is (sel-open? m) "typing @ opens the overlay mid-sentence")
    (is (= ["@everything:demo://resource/static/document/architecture.md"]
           (mapv :label (selector/matches (sources/active m) (:input m)))))))

(deftest mention-overlay-closes-on-escape
  (let [m         (type-str (mention-model) "read @arch")
        [dismissed _] (app/update-model m (msg/key-press :escape))]
    (is (sel-open? m))
    (is (not (sel-open? dismissed)) "Esc dismisses the mention overlay too")
    (is (= "read @arch" (:input dismissed)) "and leaves the buffer alone")))

(deftest mention-overlay-moves-the-highlight
  (let [m  (type-str (mention-model) "@demo")
        [m' _] (app/update-model m (msg/key-press :down))]
    (is (= 2 (count (selector/matches (sources/active m) (:input m)))))
    (is (= "@everything:demo://notes"
           (:label (selector/highlighted (sources/active m') (:selector m') (:input m')))))))

(deftest selecting-a-mention-inserts-a-reference-not-a-document
  (testing "the line stays readable; the content is attached when the message is sent"
    (let [m (type-str (mention-model) "read @arch")
          [after cmd] (app/update-model m (msg/key-press :enter))]
      (is (= "read @everything:demo://resource/static/document/architecture.md "
             (:input after)))
      (is (nil? cmd) "the UI does no I/O of its own")
      (is (not (sel-open? after)) "the overlay closes once the reference is complete"))))

(deftest a-mention-can-be-followed-by-more-typing
  (testing "the trailing space leaves the sentence to be continued"
    (let [m (type-str (mention-model) "read @arch")
          [after _] (app/update-model m (msg/key-press :enter))
          done      (type-str after "and summarize")]
      (is (= (str "read @everything:demo://resource/static/document/architecture.md "
                  "and summarize")
             (:input done)))
      (is (not (sel-open? done))))))

(deftest a-mention-mid-sentence-replaces-only-its-own-token
  (let [m (type-str (mention-model) "compare @notes")
        [after _] (app/update-model m (msg/key-press :enter))]
    (is (= "compare @everything:demo://notes " (:input after)))))

(deftest slash-and-at-do-not-interfere
  (testing "a slash mid-line stays inert, and a session without resources is unchanged"
    (let [m (type-str (mention-model) "see docs/readme")]
      (is (not (sel-open? m))))
    (let [m (type-str (mention-model) "/hel")]
      (is (sel-open? m))
      (is (= "/" (:trigger (sources/active m)))))))

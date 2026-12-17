(ns hive-olympus-emacs.input
  "Typing to an agent from Emacs: while hive.olympus follows an agent (panel
   olympus/flow), the key `s` in that panel asks for one line in the
   minibuffer and sends it to the followed agent through the :olympus/say!
   hook.

   Built on hive-vessel's :ui/prompt, so nothing here reads input inside an
   emacsclient eval: the prompt binds the key in the *hive:olympus/flow*
   buffer, the human presses it, and the answer waits in Emacs until the next
   tick drains it with :ui/take-replies. One tick every :input/poll-ms
   (default 1000), and a tick evaluates nothing in Emacs while no agent is
   followed.

   A tick, `tick!`:
     1. drain the answers of the prompt asked last and send each to its agent
        (the reply op names the agent the prompt was asked for, so an answer
        typed just before the follow moved still goes to the agent it was
        typed to), with a minibuffer line saying sent or why not;
     2. withdraw that prompt when the follow moved or ended;
     3. ask for the followed agent when it is new, and every `reask-ticks`
        ticks, so a panel buffer that was killed and repainted gets its key
        back.

   Config (:addon/config):
     :input/eval-fn   qualified symbol of (fn [elisp] -> result), default
                      hive-emacs.client/eval-elisp!
     :input/key       the key, default \"s\"
     :input/poll-ms   tick period, default 1000; <= 0 runs no ticker
     :input/from      principal of the :human origin this vessel layer
                      stamps on every say!, default \"human\"

   Hooks: :olympus.emacs.input/tick! (one tick now) and
          :olympus.emacs.input/status."
  (:require [clojure.string :as str]
            [hive-addon.protocol :as addon]
            [hive-olympus.harness :as harness]
            [hive-vessel.core :as v]
            [hive-vessel.prompt :as p]
            [hive-olympus.origin :as origin])
  (:import (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

;; SPDX-License-Identifier: MIT

(def addon-id "hive.olympus.emacs.input")
(def olympus-id "hive.olympus")
(def flow-panel-id "olympus/flow")
(def default-eval-fn 'hive-emacs.client/eval-elisp!)
(def default-key "s")
(def default-poll-ms 1000)
(def default-from "human")
(def reask-ticks 10)

;; =============================================================================
;; Pure
;; =============================================================================

(defn followed-agent
  "The agent hive.olympus follows, read off its olympus/flow panel (titled
   \"Olympus  flow  <agent-id>\"), or nil when no agent is followed."
  [panels]
  (some (fn [{pid :panel/id doc :doc}]
          (when (= flow-panel-id pid)
            (let [[a b agent] (some-> (:doc/title doc) str/trim (str/split #"\s{2,}" 3))]
              (when (and (= "Olympus" a) (= "flow" b) (not (str/blank? agent)))
                (str/trim agent)))))
        panels))

(defn prompt-id [agent-id] (str "olympus/say/" agent-id))

(defn prompt-op
  "The :ui/prompt bound to KEY in the flow panel, answering into a say to
   AGENT-ID."
  [agent-id key]
  {:op :ui/prompt
   :prompt/id (prompt-id agent-id)
   :prompt/text (str "Say to " agent-id ": ")
   :prompt/reply-op {:op :olympus/say :agent-id agent-id}
   :prompt/trigger {:panel/id flow-panel-id :key key}})

(defn say-message
  "The :olympus/say! argument for one answered reply op. The vessel layer
   stamps the origin: a key the operator typed is a :human origin whose
   principal is FROM (hive-olympus >= 0.2.8 refuses a say without one)."
  [{:keys [agent-id] :prompt/keys [answer]} from]
  {:agent-id agent-id :text answer :origin (origin/human-origin from)})

(defn feedback-op
  "A minibuffer line saying what became of one message."
  [agent-id answer]
  (if (:sent? answer)
    {:op :ui/notify :message (str "sent to " agent-id)}
    {:op :ui/notify :level :warn
     :message (str "not sent to " agent-id ": "
                   (or (:error answer) (some-> (:reason answer) name) "refused"))}))

(defn plan-steps
  "What one tick does, from the prompt asked last (ASKED, an agent id or nil),
   the agent followed now (AGENT) and the tick count."
  [asked agent ticks]
  (cond-> []
    asked (conj :drain)
    (and asked (not= asked agent)) (conj :withdraw)
    (and agent (or (not= asked agent) (zero? (mod ticks reask-ticks)))) (conj :ask)))

;; =============================================================================
;; One tick over ports
;; =============================================================================
;;
;; ports: {:panels    (fn []) -> current olympus panels
;;         :say!      (fn [{:agent-id :text :from}]) -> {:sent? ..}
;;         :dispatch! (fn [op-or-ops]) -> hive-vessel dispatch result
;;         :take!     (fn [table]) -> hive-vessel.prompt/take-replies! result}

(defn- send-all!
  "Send each answered op through say!, then one feedback line per message."
  [{:keys [say! dispatch!]} ops from]
  (let [answers (mapv (fn [op]
                        (let [msg (say-message op from)
                              answer (try (if say! (say! msg) {:sent? false :error "hive.olympus has no say hook"})
                                          (catch Throwable t {:sent? false :error (or (ex-message t) (str t))}))]
                          (assoc (if (map? answer) answer {:sent? false}) :agent-id (:agent-id msg))))
                      ops)]
    (when (seq answers)
      (dispatch! (mapv #(feedback-op (:agent-id %) %) answers)))
    answers))

(defn tick!
  "One tick against PORTS, advancing STATE {:asked :table :ticks}. Returns
   what it did. Never throws: a failure is recorded as :last-error and the
   next tick tries again."
  [ports state {:keys [key from] :or {key default-key from default-from}}]
  (try
    (let [{:keys [asked table ticks] :or {table p/empty-table ticks 0}} @state
          agent (followed-agent ((:panels ports)))
          steps (plan-steps asked agent ticks)
          drained (when (some #{:drain} steps) ((:take! ports) table))
          drain-error (:error drained)
          table (if (and drained (not drain-error)) (:table drained) table)
          sent (when (and drained (not drain-error)) (send-all! ports (:ops drained) from))
          table (if (some #{:withdraw} steps)
                  (do ((:dispatch! ports) {:op :ui/cancel-prompt :prompt/id (prompt-id asked)})
                      (p/withdraw table (prompt-id asked)))
                  table)
          ask-op (when (some #{:ask} steps) (prompt-op agent key))
          asked-r (when ask-op ((:dispatch! ports) ask-op))
          ask-error (:error asked-r)
          asked' (cond ask-error nil ask-op agent (= asked agent) asked :else nil)
          table (if (and ask-op (not ask-error)) (p/ask table ask-op) table)]
      (swap! state assoc :asked asked' :table table :ticks (inc ticks)
             :last-error (or drain-error ask-error))
      (cond-> {:agent agent :steps steps}
        (seq sent) (assoc :sent sent)
        (seq (:unknown drained)) (assoc :unknown (:unknown drained))
        drain-error (assoc :drain-error drain-error)
        ask-error (assoc :ask-error ask-error)))
    (catch Throwable t
      (swap! state assoc :last-error (or (ex-message t) (str t)))
      {:error (or (ex-message t) (str t))})))

;; =============================================================================
;; Live ports
;; =============================================================================

(defn- olympus-hooks [config]
  (let [dep (get (:mount/dependencies config) olympus-id)]
    (or (when (addon/addon? dep) (try (addon/hooks dep) (catch Throwable _ nil))) {})))

(defn live-ports
  "Ports over the hive.olympus hooks and an Emacs eval fn, both resolved at
   every call so a remount of either is picked up."
  [config]
  (let [registry (v/standard-registry)
        target (fn []
                 (or (harness/eval-port-target
                      {:olympus/eval-fn (or (:input/eval-fn config) default-eval-fn)
                       :olympus/dialect :elisp
                       :olympus/vessel-id "emacs"})
                     (throw (ex-info "olympus input: the Emacs eval fn does not resolve"
                                     {:eval-fn (or (:input/eval-fn config) default-eval-fn)}))))]
    {:panels (fn [] (when-let [f (:olympus/panels (olympus-hooks config))] (f)))
     :say! (fn [msg] (if-let [f (:olympus/say! (olympus-hooks config))]
                       (f msg)
                       {:sent? false :error "hive.olympus is absent or has no :olympus/say!"}))
     :dispatch! (fn [ops] (v/dispatch! registry (target) ops))
     :take! (fn [table] (p/take-replies! registry (target) table))}))

;; =============================================================================
;; Addon
;; =============================================================================

(defn- daemon-factory []
  (reify ThreadFactory
    (newThread [_ r]
      (doto (Thread. ^Runnable r "hive-olympus-emacs-input") (.setDaemon true)))))

(defn- start! [this runtime-config]
  (let [{:keys [state seed]} this]
    (locking state
      (if (= :active (:lifecycle @state))
        {:success? true :already-initialized? true}
        (let [config (merge seed runtime-config)
              poll-ms (long (or (:input/poll-ms config) default-poll-ms))
              ports (live-ports config)
              opts {:key (or (:input/key config) default-key)
                    :from (or (:input/from config) default-from)}
              executor (when (pos? poll-ms)
                         (doto (Executors/newSingleThreadScheduledExecutor (daemon-factory))
                           (.scheduleWithFixedDelay ^Runnable (fn [] (tick! ports state opts))
                                                    poll-ms poll-ms TimeUnit/MILLISECONDS)))]
          (swap! state assoc :lifecycle :active :ports ports :opts opts
                 :executor executor :poll-ms poll-ms)
          {:success? true :metadata {:poll-ms poll-ms :key (:key opts)}})))))

(defn- stop! [state]
  (locking state
    (let [{:keys [executor ports asked]} @state]
      (when executor (.shutdownNow ^ScheduledExecutorService executor))
      (when (and ports asked)
        (try ((:dispatch! ports) {:op :ui/cancel-prompt :prompt/id (prompt-id asked)})
             (catch Throwable _ nil)))
      (swap! state (fn [s] (-> s (assoc :lifecycle :stopped) (dissoc :executor :ports :asked :table))))
      nil)))

(defrecord InputAddon [state seed]
  addon/IAddon
  (addon-id [_] addon-id)
  (addon-type [_] :native)
  (capabilities [_] #{:olympus-input :health-reporting})
  (initialize! [this runtime-config] (start! this runtime-config))
  (shutdown! [_] (stop! state))
  (tools [_] [])
  (schema-extensions [_] [])
  (health [_]
    (let [{:keys [lifecycle asked last-error poll-ms]} @state]
      {:status (case lifecycle :active (if last-error :degraded :ok) :degraded)
       :details (cond-> {:lifecycle lifecycle :poll-ms poll-ms :asked asked}
                  last-error (assoc :last-error last-error))}))
  (excluded-tools [_] #{})
  (hooks [_]
    (if (= :active (:lifecycle @state))
      {:olympus.emacs.input/tick! (fn [] (let [{:keys [ports opts]} @state] (tick! ports state opts)))
       :olympus.emacs.input/status (fn [] (select-keys @state [:lifecycle :asked :ticks :last-error]))}
      {})))

(defn addon-ctor
  "Pure constructor resolved from the mount manifest."
  [config]
  (->InputAddon (atom {:lifecycle :created}) (or config {})))

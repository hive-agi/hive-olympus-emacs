(ns hive-olympus-emacs.input-test
  "The say key: ticks over stub ports (a stub :olympus/say! and a stub Emacs
   that keeps hive-vessel's reply queue), then the shipped input manifest
   mounted through the real mounter against a stub hive.olympus whose hooks
   are :olympus/panels and :olympus/say!, with the eval fn swapped for a fake
   Emacs that answers the drain the way the real Elisp does (printed base64
   JSON)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-addon.mount :as mount]
            [hive-addon.mount.port :as mount-port]
            [hive-addon.protocol :as addon]
            [hive-olympus-emacs.input :as input]
            [hive-olympus.origin :as origin]
            [hive-vessel.prompt :as p]
            [hive-vessel.wire :as wire]))

(defn flow-panel [agent-id]
  {:op :ui/show-panel :panel/id "olympus/flow"
   :doc {:doc/title (str "Olympus  flow  " agent-id)
         :doc/blocks [{:block/type :para :text "turn 1"}]}})

(def grid-panel
  {:op :ui/show-panel :panel/id "olympus/tab-1"
   :doc {:doc/title "Olympus  tab 1/1" :doc/blocks []}})

(def human
  "The origin the vessel layer stamps on a line the operator typed: the
   shape hive-olympus.origin/valid-origin? accepts (hive-olympus >= 0.2.8)."
  {:origin/kind :human :origin/principal "human"})

(deftest a-typed-line-carries-a-valid-human-origin
  (let [msg (input/say-message {:agent-id "ling-1" :prompt/answer "hi"} "human")]
    (is (= human (:origin msg)))
    (is (not (contains? msg :from)) "no free :from: the core reads only :origin")
    (is (origin/valid-origin? (:origin msg)))))

(deftest the-followed-agent-is-read-off-the-flow-panel
  (is (= "ling-7" (input/followed-agent [grid-panel (flow-panel "ling-7")])))
  (is (= "a b" (input/followed-agent [(flow-panel "a b")])))
  (is (nil? (input/followed-agent [grid-panel])))
  (is (nil? (input/followed-agent nil)))
  (is (nil? (input/followed-agent [(assoc-in (flow-panel "x") [:doc :doc/title] "Olympus  flow  ")]))))

(deftest a-tick-plans-drain-withdraw-and-ask
  (is (= [] (input/plan-steps nil nil 0)) "nothing followed, nothing asked: no Emacs call at all")
  (is (= [:ask] (input/plan-steps nil "a" 3)))
  (is (= [:drain] (input/plan-steps "a" "a" 3)))
  (is (= [:drain :ask] (input/plan-steps "a" "a" input/reask-ticks)) "re-asked now and then: a killed buffer gets its key back")
  (is (= [:drain :withdraw :ask] (input/plan-steps "a" "b" 3)))
  (is (= [:drain :withdraw] (input/plan-steps "a" nil 3))))

;; =============================================================================
;; Ticks over stub ports
;; =============================================================================

(defn stub-world
  "Stub ports: PANELS (an atom) is what olympus shows, SAY-ANSWER answers
   say!, and the Emacs side keeps open prompts and a reply queue the test
   types into with `type!`."
  [panels say-answer]
  (let [said (atom []) dispatched (atom []) queue (atom []) open (atom #{})]
    {:said said :dispatched dispatched :open open
     :type! (fn [id text] (when (and (contains? @open id) (seq text)) (swap! queue conj [id text])))
     :ports {:panels (fn [] @panels)
             :say! (fn [msg] (swap! said conj msg) (say-answer msg))
             :dispatch! (fn [ops]
                          (doseq [op (if (map? ops) [ops] ops)]
                            (swap! dispatched conj op)
                            (case (:op op)
                              :ui/prompt (swap! open conj (:prompt/id op))
                              :ui/cancel-prompt (do (swap! open disj (:prompt/id op))
                                                    (swap! queue (fn [q] (filterv #(not= (:prompt/id op) (first %)) q))))
                              nil))
                          {:ok {:plan/ops [] :plan/trace [] :plan/results []}})
             :take! (fn [table]
                      (let [q @queue]
                        (reset! queue [])
                        (p/resolve-replies table q)))}}))

(deftest typing-in-the-flow-panel-reaches-the-followed-agent
  (let [panels (atom [grid-panel (flow-panel "ling-1")])
        {:keys [ports said dispatched open type!]} (stub-world panels (fn [_] {:sent? true}))
        state (atom {})]
    (testing "the first tick binds the key for the followed agent"
      (is (= [:ask] (:steps (input/tick! ports state {}))))
      (is (= {:op :ui/prompt :prompt/id "olympus/say/ling-1" :prompt/text "Say to ling-1: "
              :prompt/reply-op {:op :olympus/say :agent-id "ling-1"}
              :prompt/trigger {:panel/id "olympus/flow" :key "s"}}
             (last @dispatched))))
    (testing "what the human typed is said to that agent, as human, with a sent line"
      (type! "olympus/say/ling-1" "stop and report")
      (type! "olympus/say/ling-1" "then wait")
      (type! "forged" "never asked")
      (let [r (input/tick! ports state {})]
        (is (= [{:agent-id "ling-1" :text "stop and report" :origin human}
                {:agent-id "ling-1" :text "then wait" :origin human}]
               @said))
        (is (= [true true] (mapv :sent? (:sent r))))
        (is (= [{:op :ui/notify :message "sent to ling-1"} {:op :ui/notify :message "sent to ling-1"}]
               (take-last 2 @dispatched)))))
    (testing "the follow moves: the old key is withdrawn, the new agent asked"
      (reset! panels [(flow-panel "ling-2")])
      (type! "olympus/say/ling-1" "typed before the move")
      (let [r (input/tick! ports state {})]
        (is (= [:drain :withdraw :ask] (:steps r)))
        (is (= {:agent-id "ling-1" :text "typed before the move" :origin human} (last @said))
            "an answer goes to the agent it was typed to")
        (is (= #{"olympus/say/ling-2"} @open))))
    (testing "the follow ends: the key is withdrawn and later ticks touch nothing"
      (reset! panels [grid-panel])
      (is (= [:drain :withdraw] (:steps (input/tick! ports state {}))))
      (is (= #{} @open))
      (let [n (count @dispatched)]
        (is (= [] (:steps (input/tick! ports state {}))))
        (is (= n (count @dispatched)))))))

(deftest a-refusal-or-a-throwing-say-is-told-not-hidden
  (let [panels (atom [(flow-panel "ling-9")])
        answers (atom [{:sent? false :reason :not-running}
                       {:sent? false :error "unknown agent ling-9"}
                       ::throw])
        {:keys [ports dispatched type!]} (stub-world panels (fn [_]
                                                              (let [a (first @answers)]
                                                                (swap! answers rest)
                                                                (if (= ::throw a) (throw (ex-info "boom" {})) a))))
        state (atom {})]
    (input/tick! ports state {})
    (doseq [t ["a" "b" "c"]] (type! "olympus/say/ling-9" t))
    (let [r (input/tick! ports state {})]
      (is (= [false false false] (mapv :sent? (:sent r))))
      (is (= [{:op :ui/notify :level :warn :message "not sent to ling-9: not-running"}
              {:op :ui/notify :level :warn :message "not sent to ling-9: unknown agent ling-9"}
              {:op :ui/notify :level :warn :message "not sent to ling-9: boom"}]
             (take-last 3 @dispatched))))))

(deftest a-failing-emacs-degrades-and-recovers
  (let [panels (atom [(flow-panel "ling-1")])
        down? (atom true)
        {:keys [ports]} (stub-world panels (fn [_] {:sent? true}))
        ports (update ports :dispatch! (fn [d] (fn [ops] (if @down? {:error {:failure/reason :execute-threw}} (d ops)))))
        state (atom {})]
    (is (= {:failure/reason :execute-threw} (:ask-error (input/tick! ports state {}))))
    (is (nil? (:asked @state)) "not asked, so the next tick asks again")
    (reset! down? false)
    (is (= [:ask] (:steps (input/tick! ports state {}))))
    (is (= "ling-1" (:asked @state)))
    (is (nil? (:last-error @state)))
    (testing "a port that throws is recorded, never thrown into the ticker"
      (is (string? (:error (input/tick! (assoc ports :panels (fn [] (throw (ex-info "olympus gone" {})))) state {}))))
      (is (= "olympus gone" (:last-error @state))))))

;; =============================================================================
;; The manifest through the real mounter
;; =============================================================================

(defrecord StubAddon [id hook-map]
  addon/IAddon
  (addon-id [_] id)
  (addon-type [_] :native)
  (capabilities [_] #{})
  (initialize! [_ _] {:success? true})
  (shutdown! [_] nil)
  (tools [_] [])
  (schema-extensions [_] [])
  (health [_] {:status :ok})
  (excluded-tools [_] #{})
  (hooks [_] hook-map))

(def olympus-panels (atom []))
(def said (atom []))
(def emacs-queue (atom []))
(def evaluated (atom []))

(defn olympus-stub-ctor [_]
  (->StubAddon "hive.olympus"
               {:olympus/panels (fn [] @olympus-panels)
                :olympus/say! (fn [msg] (swap! said conj msg) {:sent? true})}))

(defn emacs-stub-ctor [_] (->StubAddon "hive.emacs" {}))

(defn fake-eval-elisp!
  "Emacs as hive-vessel's Elisp drives it: the drain answers the queue as
   printed base64 JSON and empties it; everything else answers t."
  [code]
  (swap! evaluated conj code)
  (if (str/includes? code "base64-encode-string")
    (let [q @emacs-queue]
      (reset! emacs-queue [])
      (str "\"" (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String (wire/write-json q) "UTF-8")) "\""))
    "t"))

(defn manifest [file]
  (some-> (io/resource (str "META-INF/hive-addons/" file)) slurp edn/read-string))

(deftest the-input-manifest-mounts-and-a-typed-line-is-said
  (reset! olympus-panels [(flow-panel "ling-3")])
  (reset! said []) (reset! emacs-queue []) (reset! evaluated [])
  (let [spec (update (manifest "hive-olympus-emacs-input.edn") :addon/config assoc
                     :input/eval-fn 'hive-olympus-emacs.input-test/fake-eval-elisp!
                     :input/poll-ms 0)
        host (mount/atom-mount-host)
        report (mount/mount! (mount/solve [spec
                                           {:addon/id "hive.olympus" :addon/type :native
                                            :addon/init-ns "hive-olympus-emacs.input-test" :addon/init-fn "olympus-stub-ctor"
                                            :addon/capabilities #{}}
                                           {:addon/id "hive.emacs" :addon/type :native
                                            :addon/init-ns "hive-olympus-emacs.input-test" :addon/init-fn "emacs-stub-ctor"
                                            :addon/capabilities #{}}])
                             host)
        brick (mount-port/registered host "hive.olympus.emacs.input")
        tick! (:olympus.emacs.input/tick! (addon/hooks brick))]
    (try
      (is (:ok? report) (pr-str (:mounted report)))
      (is (= "hive.olympus.emacs.input" (last (:order report))))
      (is (= #{"hive.olympus" "hive.emacs"} (:addon/dependencies (manifest "hive-olympus-emacs-input.edn"))))
      (is (= 'hive-emacs.client/eval-elisp! (get-in (manifest "hive-olympus-emacs-input.edn") [:addon/config :input/eval-fn])))
      (is (= [:ask] (:steps (tick!))))
      (is (str/includes? (last @evaluated) "(define-key hive-vessel--prompt-map (kbd \"s\")"))
      (is (str/includes? (last @evaluated) "*hive:olympus/flow*"))
      (is (not (str/includes? (last @evaluated) "olympus/say\" :agent-id")) "the reply op stays in the JVM")
      (reset! emacs-queue [["olympus/say/ling-3" "olá, report"]])
      (let [r (tick!)]
        (is (= [{:agent-id "ling-3" :text "olá, report" :origin human}] @said))
        (is (= [true] (mapv :sent? (:sent r)))))
      (is (= :ok (:status (addon/health brick))))
      (finally
        (mount/teardown! host (:order report))
        (is (str/includes? (last @evaluated) "hive-vessel--prompt-keys") "shutdown withdraws the key")))))

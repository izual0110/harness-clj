(ns harness-clj.agent-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [harness-clj.agent :as agent]
            [harness-clj.agent-log :as agent-log]
            [harness-clj.chat-model :as chat-model]
            [harness-clj.tools.tools :as tools])
  (:import [java.net URI]))

(defn- test-tools [registry]
  {:tools registry
   :specs (#'tools/specs registry)
   :exec-fn (partial #'tools/execute-tool registry)})

(deftest load-config-test
  (let [config (agent/load-config)
        {:keys [host timeout-ms model parameters]} (:llm config)
        uri (URI/create host)]
    (is (string? (:base-dir config)))
    (is (contains? #{"http" "https"} (.getScheme uri)))
    (is (some? (.getHost uri)))
    (is (pos? timeout-ms))
    (is (string? model))
    (is (= "/v1" (.getPath uri)))
    (is (= "none" (:reasoning_effort parameters)))
    (is (= config (agent/load-config "harness.edn"))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"resource not found"
                       (agent/load-config "missing-harness.edn"))))

(deftest initial-history-test
  (let [ai-agent (agent/create-agent {:client ::client
                                     :system-prompts [{:role "system" :content "Be brief"}]
                                     :tools (test-tools {})})]
    (is (= {:history [] :tool-calls 0 :context-tokens nil} @(:state ai-agent)))))

(deftest message-history-test
  (let [ai-agent (agent/create-agent {:client ::client
                                     :system-prompts []
                                     :tools (test-tools {})})]
    (agent/add-user-message ai-agent "Hello")
    (agent/append-message ai-agent {:role "assistant" :content "Hi!"})
    (agent/add-user-message ai-agent "What next?")
    (is (= [{:role "user" :content "Hello"}
            {:role "assistant" :content "Hi!"}
            {:role "user" :content "What next?"}]
           (:history @(:state ai-agent))))))

(deftest tool-message-history-test
  (let [ai-agent (agent/create-agent {:client ::client :system-prompts [] :tools (test-tools {})})]
    (agent/add-tool-message ai-agent "call-read" "Read" "File contents")
    (agent/add-tool-message ai-agent nil "Read" "More contents")
    (is (= [{:role "tool" :tool_call_id "call-read" :tool_name "Read"
             :content "File contents"}
            {:role "tool" :tool_name "Read" :content "More contents"}]
           (:history @(:state ai-agent))))))

(deftest cleanup-messages-test
  (let [ai-agent (agent/create-agent {:client ::client :system-prompts [] :tools (test-tools {})})]
    (agent/add-user-message ai-agent "Hello")
    (agent/append-message ai-agent {:role "assistant" :content "Hi!"})
    (swap! (:state ai-agent) assoc :context-tokens 32)
    (agent/cleanup-messages ai-agent)
    (is (= [] (:history @(:state ai-agent))))
    (is (nil? (:context-tokens @(:state ai-agent))))
    (agent/add-user-message ai-agent "Start again")
    (is (= [{:role "user" :content "Start again"}]
           (:history @(:state ai-agent))))))

(defn- recording-chat [requests responses]
  (fn [client messages tool-specs]
    (let [index (count @requests)]
      (swap! requests conj {:client client :messages messages :tools tool-specs})
      (nth responses index))))

(deftest send-message-test
  (let [ai-agent (agent/create-agent {:client ::client
                                     :system-prompts [{:role "system" :content "Be brief"}
                                                      {:role "system" :content "Be helpful"}]
                                     :tools (test-tools {})})
        requests (atom [])
        responses [{:model "test-model"
                    :message {:role "assistant" :content "Hi!"}
                    :done true}
                   {:model "test-model"
                    :message {:role "assistant" :content "Let's code."}
                    :done true}]]
    (with-redefs [agent/ai-agent ai-agent
                  chat-model/chat (recording-chat requests responses)]
      (is (= "Hi!" (agent/send-message "Hello")))
      (is (= {:history [{:role "user" :content "Hello"}
                        {:role "assistant" :content "Hi!"}]
              :tool-calls 0
              :context-tokens nil}
             @(:state ai-agent)))
      (is (= "Let's code." (agent/send-message "What next?"))))
    (is (= [{:client ::client
             :tools []
             :messages [{:role "system" :content "Be brief"}
                        {:role "system" :content "Be helpful"}
                        {:role "user" :content "Hello"}]}
            {:client ::client
             :tools []
             :messages [{:role "system" :content "Be brief"}
                        {:role "system" :content "Be helpful"}
                        {:role "user" :content "Hello"}
                        {:role "assistant" :content "Hi!"}
                        {:role "user" :content "What next?"}]}]
           @requests))
    (is (= {:history [{:role "user" :content "Hello"}
                      {:role "assistant" :content "Hi!"}
                      {:role "user" :content "What next?"}
                      {:role "assistant" :content "Let's code."}]
            :tool-calls 0
            :context-tokens nil}
           @(:state ai-agent)))))

(deftest empty-tool-calls-test
  (doseq [calls [nil []]]
    (testing (pr-str calls)
      (let [ai-agent (agent/create-agent {:client ::client :system-prompts [] :tools (test-tools {})})
            response {:message {:role "assistant" :content "Done" :tool_calls calls}}]
        (with-redefs [agent/ai-agent ai-agent
                      chat-model/chat (recording-chat (atom []) [response])]
          (is (= "Done" (agent/send-message "Hello"))))
        (is (= {:history [{:role "user" :content "Hello"}
                          {:role "assistant" :content "Done" :tool_calls calls}]
                :tool-calls 0
                :context-tokens nil}
               @(:state ai-agent)))))))

(def ^:private read-definition
  {:description "Read a file"
   :parameters {:type "object"
                :properties {:file-path {:type "string"}}
                :required ["file-path"]}})

(defn- read-call [arguments]
  {:function {:name "Read" :arguments arguments}})

(deftest tool-call-test
  (let [executions (atom [])
        registry {"Read" (assoc read-definition :call
                                (fn [arguments]
                                  (swap! executions conj arguments)
                                  {:isError false :content "1\t# Project"}))}
        tool-set (test-tools registry)
        tool-specs (:specs tool-set)
        ai-agent (agent/create-agent {:client ::client
                                     :system-prompts [{:role "system" :content "Be brief"}]
                                     :tools tool-set})
        call (assoc (read-call {:file-path "README.md"}) :id "call-read" :type "function")
        response {:message {:role "assistant" :content "I'll read it." :tool_calls [call]}}
        final-response {:message {:role "assistant" :content "This is Project."}}
        requests (atom [])
        user {:role "user" :content "Describe this project"}]
    (with-redefs [agent/ai-agent ai-agent
                  chat-model/chat (recording-chat requests [response final-response])]
      (is (= (get-in final-response [:message :content])
             (agent/send-message (:content user)))))
    (is (= [{:file-path "README.md"}] @executions))
    (let [tool-message {:role "tool" :tool_name "Read" :tool_call_id "call-read"
                        :content "1\t# Project"}
          initial-messages [{:role "system" :content "Be brief"} user]]
      (is (= [{:client ::client :tools tool-specs :messages initial-messages}
              {:client ::client :tools tool-specs
               :messages (conj initial-messages (:message response) tool-message)}]
             @requests))
      (is (= [user (:message response) tool-message (:message final-response)]
             (:history @(:state ai-agent)))))))

(deftest multiple-tool-calls-test
  (let [executions (atom [])
        registry {"Read" (assoc read-definition :call
                                (fn [{:keys [file-path]}]
                                  (swap! executions conj file-path)
                                  {:isError false :content (str file-path ": Привет")}))}
        ai-agent (agent/create-agent {:client ::client :system-prompts []
                                     :tools (test-tools registry)})
        response {:message {:role "assistant" :content ""
                            :tool_calls (mapv #(read-call {:file-path %})
                                              ["one.clj" "two.clj" "three.clj"])}}
        final-response {:message {:role "assistant" :content "Read all three."}}
        requests (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  chat-model/chat (recording-chat requests [response final-response])]
      (is (= (get-in final-response [:message :content])
             (agent/send-message "Read three files"))))
    (is (= 2 (count @requests)))
    (is (= ["one.clj" "two.clj" "three.clj"] @executions))
    (let [messages (filterv #(= "tool" (:role %)) (:history @(:state ai-agent)))]
      (is (= ["Read" "Read" "Read"] (mapv :tool_name messages)))
      (is (= ["one.clj: Привет" "two.clj: Привет" "three.clj: Привет"]
             (mapv :content messages)))
      (is (= (into [{:role "user" :content "Read three files"} (:message response)] messages)
             (:messages (second @requests)))))))

(deftest tool-error-message-test
  (let [tool-error {:isError true :content "файл не найден: missing.clj"}
        registry {"Read" (assoc read-definition :call (constantly tool-error))}
        ai-agent (agent/create-agent {:client ::client :system-prompts []
                                     :tools (test-tools registry)})
        call (read-call {:file-path "missing.clj"})
        response {:message {:role "assistant" :tool_calls [call]}}
        final-response {:message {:role "assistant" :content "File unavailable."}}
        requests (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  chat-model/chat (recording-chat requests [response final-response])]
      (is (= (get-in final-response [:message :content])
             (agent/send-message "Read the missing file"))))
    (let [tool-message {:role "tool" :tool_name "Read" :content (:content tool-error)}]
      (is (= tool-message
             (first (filterv #(= "tool" (:role %)) (:history @(:state ai-agent))))))
      (is (= [{:role "user" :content "Read the missing file"} (:message response) tool-message]
             (:messages (second @requests))))
      (is (= (:message final-response) (last (:history @(:state ai-agent))))))))

(deftest invalid-tool-call-recovery-test
  (doseq [[tool-name arguments error-detail] [["MissingTool" {} "MissingTool"]
                                              ["Glob" {:pattern 10} "pattern"]]]
    (testing (str tool-name " " (pr-str arguments))
      (let [ai-agent (agent/create-agent {:client ::client :system-prompts []
                                         :tools (:tools agent/ai-agent)})
            call {:id "failed-call" :function {:name tool-name :arguments arguments}}
            responses [{:message {:role "assistant" :content "" :tool_calls [call]}}
                       {:message {:role "assistant" :content "Done"}}]
            requests (atom [])]
        (with-redefs [agent/ai-agent ai-agent
                      chat-model/chat (recording-chat requests responses)]
          (agent/send-message "Use a tool"))
        (let [{:keys [content] :as message} (last (get-in @requests [1 :messages]))]
          (is (= {:role "tool" :tool_name tool-name :tool_call_id (:id call)}
                 (select-keys message [:role :tool_name :tool_call_id])))
          (is (and (string? content) (str/includes? content error-detail))
              (str "Expected a tool error mentioning " error-detail ", got " (pr-str content))))))))

(deftest successive-tool-rounds-test
  (let [executions (atom [])
        ai-agent (agent/create-agent
                  {:client ::client :system-prompts [] :max-turns 3
                   :tools {:specs []
                           :exec-fn (fn [call]
                                      (swap! executions conj call)
                                      {:isError false :content (get-in call [:function :arguments :file-path])})}})
        first-call (read-call {:file-path "one.clj"})
        second-call (read-call {:file-path "two.clj"})
        responses [{:message {:role "assistant" :content "" :tool_calls [first-call]}}
                   {:message {:role "assistant" :content "" :tool_calls [second-call]}}
                   {:message {:role "assistant" :content "Done"}}]
        requests (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  chat-model/chat (recording-chat requests responses)]
      (is (= (get-in (last responses) [:message :content])
             (agent/send-message "Read both files"))))
    (is (= [first-call second-call] @executions))
    (is (= [1 3 5] (mapv #(count (:messages %)) @requests)))
    (is (= [{:role "user" :content "Read both files"}
            (:message (first responses))
            {:role "tool" :tool_name "Read" :content "one.clj"}
            (:message (second responses))
            {:role "tool" :tool_name "Read" :content "two.clj"}]
           (:messages (last @requests))))
    (is (= (:message (last responses))
           (last (:history @(:state ai-agent)))))))

(deftest send-message-logs-timings-and-token-counts-test
  (let [ai-agent (agent/create-agent
                  {:client ::client :system-prompts [{:role "system" :content "Review"}]
                   :tools {:specs []
                           :exec-fn (constantly {:isError false :content "Contents"})}})
        responses [{:usage {:prompt_tokens 12 :completion_tokens 3}
                    :message {:role "assistant"
                              :tool_calls [(read-call {:file-path "one.clj"})
                                           (read-call {:file-path "two.clj"})]}}
                   {:usage {:prompt_tokens 21 :completion_tokens 2}
                    :message {:role "assistant" :content "Done"}}]
        chat (recording-chat (atom []) responses)
        events (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  agent-log/request (fn [messages tokens]
                                      (swap! events conj [:context (count messages) tokens]))
                  agent-log/response (fn [_ elapsed-ms] (swap! events conj [:response elapsed-ms]))
                  agent-log/tool (fn [_ _ elapsed-ms] (swap! events conj [:tool elapsed-ms]))
                  chat-model/chat (fn [& args]
                                    (swap! events conj [:chat])
                                    (apply chat args))]
      (is (= "Done" (agent/send-message "Read both files"))))
    (is (= [:context :chat :response :tool :tool :context :chat :response]
           (mapv first @events)))
    (is (= [[:context 2 6] [:context 5 15]]
           (filterv #(= :context (first %)) @events)))
    (is (= 23 (:context-tokens @(:state ai-agent))))
    (is (every? (comp nat-int? second)
                (filter #(#{:response :tool} (first %)) @events)))))

(deftest send-message-retains-context-tokens-test
  (let [ai-agent (agent/create-agent {:client ::client :system-prompts [] :tools (test-tools {})})
        responses [{:usage {:prompt_tokens 18 :completion_tokens 0}
                    :message {:role "assistant" :content "Hi"}}
                   {:usage {:prompt_tokens 25}
                    :message {:role "assistant" :content "Bye"}}]
        counts (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  agent-log/request (fn [_ tokens] (swap! counts conj tokens))
                  chat-model/chat (recording-chat (atom []) responses)]
      (agent/send-message "Hello")
      (agent/send-message "Goodbye"))
    (is (= [2 18] @counts))
    (is (= 18 (:context-tokens @(:state ai-agent))))))

(deftest failed-request-logs-context-test
  (let [ai-agent (agent/create-agent {:client ::client :system-prompts [] :tools (test-tools {})})
        contexts (atom [])]
    (with-redefs [agent/ai-agent ai-agent
                  agent-log/request (fn [messages tokens] (swap! contexts conj [messages tokens]))
                  chat-model/chat (fn [& _] (throw (ex-info "LLM unavailable" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"LLM unavailable"
                            (agent/send-message "Hello"))))
    (is (= [[[{:role "user" :content "Hello"}] 2]] @contexts))))

(deftest turn-limit-test
  (doseq [limit [1 2]]
    (let [executions (atom 0)
          ai-agent (agent/create-agent
                    {:client ::client :system-prompts [] :max-turns limit
                     :tools {:specs []
                             :exec-fn (fn [_]
                                        (swap! executions inc)
                                        {:isError false :content "Contents"})}})
          response {:message {:role "assistant" :content ""
                              :tool_calls [(read-call {:file-path "one.clj"})
                                           (read-call {:file-path "two.clj"})]}}
          requests (atom [])
          limit-events (atom [])]
      (with-redefs [agent/ai-agent ai-agent
                    agent-log/turn-limit-reached #(swap! limit-events conj %)
                    chat-model/chat (recording-chat requests (repeat limit response))]
        (is (= {:isError true
                :content (str "Достигнут предел в " limit " итераций — задача не завершена.")}
               (agent/send-message "Keep reading"))))
      (is (= (* 2 limit) @executions))
      (is (= limit (count @requests)))
      (is (= [limit] @limit-events))
      (is (= (inc (* 3 limit)) (count (:history @(:state ai-agent))))))))

(deftest final-answer-on-last-turn-test
  (doseq [limit [1 2]]
    (let [ai-agent (agent/create-agent
                    {:client ::client :system-prompts [] :max-turns limit
                     :tools {:specs []
                             :exec-fn (constantly {:isError false :content "Contents"})}})
          tool-response {:message {:role "assistant" :content ""
                                   :tool_calls [(read-call {:file-path "one.clj"})]}}
          final-response {:message {:role "assistant" :content "Done"}}
          responses (conj (vec (repeat (dec limit) tool-response)) final-response)
          requests (atom [])
          limit-events (atom [])]
      (with-redefs [agent/ai-agent ai-agent
                    agent-log/turn-limit-reached #(swap! limit-events conj %)
                    chat-model/chat (recording-chat requests responses)]
        (is (= (get-in final-response [:message :content])
               (agent/send-message "Read and answer"))))
      (is (= (:message final-response) (last (:history @(:state ai-agent)))))
      (is (= limit (count @requests)))
      (is (= [] @limit-events)))))

(deftest turn-limit-config-test
  (is (= 10 (:max-turns (agent/create-agent {}))))
  (doseq [limit [1 3 10]]
    (is (= limit (:max-turns (agent/create-agent {:max-turns limit}))))))

(deftest invalid-turn-limit-test
  (doseq [limit [nil 0 -1 1.5 "10"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":max-turns must be a positive integer"
                         (agent/create-agent {:max-turns limit})))))

(deftest default-tools-test
  (let [tool-set (:tools agent/ai-agent)]
    (is (identical? (:guard agent/ai-agent) (:guard tool-set)))
    (is (fn? (get-in tool-set [:tools "Read" :call])))
    (is (fn? (get-in tool-set [:tools "Glob" :call])))
    (is (fn? (:exec-fn tool-set)))
    (is (= (:specs (tools/create-tools (:guard agent/ai-agent))) (:specs tool-set)))
    (is (= #{"Read" "Glob"}
           (set (map #(get-in % [:function :name]) (:specs tool-set)))))))

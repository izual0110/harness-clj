(ns harness-clj.chat-model-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [harness-clj.chat-model :as chat-model])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.net.http HttpClient]
           [java.nio.charset StandardCharsets]
           [java.time Duration]))

(defn- with-server [status response f]
  (let [requests (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/v1/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (with-open [exchange exchange]
                          (let [body (slurp (.getRequestBody exchange) :encoding "UTF-8")
                                bytes (.getBytes ^String response StandardCharsets/UTF_8)]
                            (swap! requests conj
                                   {:method (.getRequestMethod exchange)
                                    :path (.getPath (.getRequestURI exchange))
                                    :authorization (.getFirst (.getRequestHeaders exchange) "Authorization")
                                    :raw-body body
                                    :content-type (.getFirst (.getRequestHeaders exchange)
                                                             "Content-Type")
                                    :body (when (seq body)
                                            (json/read-str body :key-fn keyword))})
                            (.set (.getResponseHeaders exchange) "Content-Type" "application/json")
                            (.sendResponseHeaders exchange status (alength bytes))
                            (with-open [out (.getResponseBody exchange)]
                              (.write out bytes)))))))
    (.start server)
    (try
      (let [config {:llm {:host (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/v1/")
                             :timeout-ms 5000
                             :model "test-model"
                             :parameters {:temperature 0.8}}}
            client (chat-model/create-client config)]
        (try
          (f client requests)
          (finally
            (chat-model/close client))))
      (finally
        (.stop server 0)))))

(deftest create-client-test
  (let [config {:base-dir "."
                :llm {:host "http://127.0.0.1:11434"
                         :timeout-ms 1234
                         :model "test-model"
                         :parameters {}}}
        client (chat-model/create-client config)]
    (try
      (is (= config (:config client)))
      (is (instance? HttpClient (:internal-http-client client)))
      (is (= (Duration/ofMillis 1234)
             (.orElse (.connectTimeout ^HttpClient (:internal-http-client client)) nil)))
      (finally
        (chat-model/close client)))))

(deftest close-test
  (with-server 200 "{}"
    (fn [client requests]
      (chat-model/list-models client)
      (is (nil? (chat-model/close client)))
      (is (.isTerminated ^HttpClient (:internal-http-client client)))
      (is (nil? (chat-model/close client)))
      (is (thrown? java.io.IOException (chat-model/list-models client)))
      (is (= 1 (count @requests))))))

(defn- completion [message]
  (json/write-str {:choices [{:message message :finish_reason "stop"}]
                   :usage {:prompt_tokens 12 :completion_tokens 3}}))

(deftest chat-test
  (let [message {:role "assistant" :content "Привет!"}]
    (with-server 200 (completion message)
      (fn [client requests]
        (let [messages [{:role "user" :content "Привет"}]
              tools [{:type "function" :function {:name "Read"}}]
              result (chat-model/chat client messages tools)
              request (first @requests)]
          (is (= {:message message :finish_reason "stop"
                  :usage {:prompt_tokens 12 :completion_tokens 3}} result))
          (is (= "POST" (:method request)))
          (is (= "/v1/chat/completions" (:path request)))
          (is (= "application/json" (:content-type request)))
          (is (nil? (:authorization request)))
          (is (= {:model "test-model" :temperature 0.8 :stream false
                  :messages messages :tools tools} (:body request))))))))

(deftest tool-calls-round-trip-test
  (let [wire-call {:id "call-1" :type "function"
                   :function {:name "Read" :arguments "{\"file-path\":\"README.md\"}"}}
        assistant {:role "assistant" :content nil :tool_calls [wire-call]}
        tools [{:type "function" :function {:name "Read"}}]]
    (with-server 200 (completion assistant)
      (fn [client requests]
        (let [messages [{:role "user" :content "Read README"}]
              result (chat-model/chat client messages tools)
              normalized (:message result)
              tool-message {:role "tool" :tool_name "Read" :tool_call_id "call-1"
                            :content "README"}]
          (is (= {:file-path "README.md"}
                 (get-in normalized [:tool_calls 0 :function :arguments])))
          (chat-model/chat client (conj messages normalized tool-message) tools)
          (let [body (:body (second @requests))]
            (is (= tools (:tools body)))
            (is (= [wire-call] (get-in body [:messages 1 :tool_calls])))
            (is (= (dissoc tool-message :tool_name) (get-in body [:messages 2])))))))))

(deftest list-models-and-auth-test
  (with-server 200 "{\"data\":[{\"id\":\"test-model\"}]}"
    (fn [client requests]
      (is (= {:data [{:id "test-model"}]}
             (chat-model/list-models (assoc client :api-key "test-key"))))
      (is (= "GET" (:method (first @requests))))
      (is (= "/v1/models" (:path (first @requests))))
      (is (= "Bearer test-key" (:authorization (first @requests))))
      (is (nil? (:body (first @requests)))))))

(deftest errors-test
  (doseq [[status body] [[429 "{\"error\":{\"message\":\"rate limit\"}}"]
                         [502 "Bad Gateway"]]]
    (testing (str "HTTP " status)
      (with-server status body
        (fn [client _]
          (let [error (try (chat-model/chat client [] [])
                           (catch clojure.lang.ExceptionInfo e e))]
            (is (instance? clojure.lang.ExceptionInfo error))
            (is (= status (:status (ex-data error))))
            (is (= body (:body (ex-data error)))))))))
  (with-server 200 "{\"error\":{\"message\":\"generation failed\"}}"
    (fn [client _]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"generation failed"
                            (chat-model/chat client [] [])))))
  (with-server 200 "{\"choices\":[]}"
    (fn [client _]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no assistant message"
                            (chat-model/chat client [] []))))))

(deftest chat-parameters-test
  (with-server 200 (completion {:role "assistant" :content "Done"})
    (fn [client requests]
      (chat-model/chat (assoc-in client [:config :llm :parameters]
                                 {:temperature 0 :reasoning_effort "none" :stream true})
                       [] [])
      (is (= {:model "test-model" :temperature 0 :reasoning_effort "none"
              :stream false :messages []}
             (:body (first @requests)))))))

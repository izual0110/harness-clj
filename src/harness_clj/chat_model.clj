(ns harness-clj.chat-model
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [harness-clj.agent-log :as agent-log])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]))

(defn create-client
  "Creates a reusable synchronous OpenAI-compatible client."
  [config]
  (let [{:keys [timeout-ms api-key-env]} (:llm config)
        api-key (when api-key-env (System/getenv api-key-env))]
    (when (and api-key-env (str/blank? api-key))
      (throw (ex-info "Missing LLM API key environment variable" {:env api-key-env})))
    {:config config
     :api-key api-key
     :internal-http-client (-> (HttpClient/newBuilder)
                               (.connectTimeout (Duration/ofMillis timeout-ms))
                               (.build))}))

(defn close
  "Closes the underlying HTTP client, waiting for ongoing requests to finish."
  [{:keys [internal-http-client]}]
  (.close ^HttpClient internal-http-client))

(defn- request! [{:keys [config internal-http-client api-key]} method path body]
  (let [{:keys [host timeout-ms]} (:llm config)
        url (str (str/replace host #"/+$" "") path)
        request-body (when body (json/write-str body :escape-unicode false))
        builder (cond-> (-> (HttpRequest/newBuilder (URI/create url))
                            (.timeout (Duration/ofMillis timeout-ms))
                            (.header "Accept" "application/json"))
                  api-key (.header "Authorization" (str "Bearer " api-key)))
        request (.build (if (= method :get)
                          (.GET builder)
                          (-> builder
                              (.header "Content-Type" "application/json")
                              (.POST (HttpRequest$BodyPublishers/ofString request-body)))))
        response (.send ^HttpClient internal-http-client
                        (agent-log/debug-http-request request request-body)
                        (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
        status (.statusCode (agent-log/debug-http-response response))
        raw-body (.body response)]
    (when-not (<= 200 status 299)
      (throw (ex-info (str "LLM request failed: HTTP " status)
                      {:status status :url url :body raw-body})))
    (let [result (json/read-str raw-body :key-fn keyword)]
      (when-let [error (:error result)]
        (throw (ex-info (str "LLM error: " (if (map? error) (:message error) error))
                        {:status status :url url :body result})))
      result)))

(defn- decode-tool-call [call]
  (let [arguments (get-in call [:function :arguments])]
    (when-not (and (string? (:id call)) (not (str/blank? (:id call))))
      (throw (ex-info "Tool call is missing an id" {:call call})))
    (let [decoded (if (string? arguments)
                    (json/read-str arguments :key-fn keyword)
                    arguments)]
      (when-not (map? decoded)
        (throw (ex-info "Tool arguments must be an object" {:call-id (:id call)})))
      (assoc-in call [:function :arguments] decoded))))

(defn- encode-tool-call [call]
  (-> (select-keys call [:id :type :function])
      (assoc :type "function")
      (update-in [:function :arguments]
                 #(json/write-str % :escape-unicode false))))

(defn- encode-message [{:keys [role tool_calls tool_call_id] :as message}]
  (when (and (= role "tool") (str/blank? tool_call_id))
    (throw (ex-info "Tool message is missing tool_call_id" {})))
  (cond-> (select-keys message [:role :content :tool_call_id])
    (seq tool_calls) (assoc :tool_calls (mapv encode-tool-call tool_calls))))

(defn- normalize-response [response]
  (let [{:keys [message finish_reason]} (first (:choices response))]
    (when-not (map? message)
      (throw (ex-info "LLM response has no assistant message" {:body response})))
    (cond-> {:message (cond-> (select-keys message [:role :content])
                        (seq (:tool_calls message))
                        (assoc :tool_calls (mapv decode-tool-call (:tool_calls message))))
             :finish_reason finish_reason}
      (:usage response) (assoc :usage (:usage response)))))

(defn chat
  "POST /chat/completions. Normalizes tool arguments for the agent."
  [client messages tools]
  (let [{:keys [model parameters]} (get-in client [:config :llm])
        body (cond-> (assoc (dissoc parameters :tools :n) :model model :stream false
                           :messages (mapv encode-message messages))
               (seq tools) (assoc :tools tools))]
    (normalize-response (request! client :post "/chat/completions" body))))

(defn list-models
  "GET /models. Returns the OpenAI-compatible response, including :data."
  [client]
  (request! client :get "/models" nil))

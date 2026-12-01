(ns com.fulcrologic.fulcro.headless.loopback-remotes-spec
  "Tests for the headless loopback remotes namespace.

   This namespace tests Ring session handling with Fulcro headless loopback remotes:
   1. Create a Ring handler with session middleware
   2. Use fulcro-ring-remote to interact with it
   3. Verify that session state persists across requests

   The tests simulate a login/logout flow where:
   - Login stores user info in session
   - Subsequent requests see the logged-in user
   - Logout clears the session"
  (:require
    [clojure.core.async :as async]
    [com.fulcrologic.fulcro.algorithms.transit :as transit]
    [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
    [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
    [com.fulcrologic.fulcro.data-fetch :as df]
    [com.fulcrologic.fulcro.headless :as ct]
    [com.fulcrologic.fulcro.headless.loopback-remotes :as ctr]
    [com.fulcrologic.fulcro.mutations :as m :refer [defmutation]]
    [com.fulcrologic.fulcro.raw.application :as rapp]
    [com.wsscode.pathom.connect :as pc]
    [com.wsscode.pathom.core :as p]
    [edn-query-language.core :as eql]
    [fulcro-spec.core :refer [assertions behavior component specification]]
    [ring.middleware.session :refer [wrap-session]]
    [ring.middleware.session.memory :refer [memory-store]]))

(declare =>)

;; =============================================================================
;; Session-Aware Ring Handler
;; =============================================================================

(defn make-api-handler
  "Create an API handler that processes Fulcro requests.
   Uses the session to track logged-in user."
  []
  (fn [{:keys [body session]}]
    (let [;; Parse transit request body
          body-str        (if (string? body) body (slurp body))
          eql             (transit/transit-str->clj body-str)
          ;; Extract the mutation/query
          ;; Note: Fulcro sends mutations as LazySeq, so use seq? not list?
          request         (first eql)
          mutation-sym    (when (seq? request) (first request))
          mutation-params (when (seq? request) (second request))]
      (case mutation-sym
        ;; Login mutation - stores user in session
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/login
        (let [{:keys [username password]} mutation-params]
          (if (and (= username "admin") (= password "secret"))
            {:status  200
             :headers {"Content-Type" "application/transit+json"}
             :session (assoc session :user {:user/id 1 :user/name "Admin User" :user/role :admin})
             :body    (transit/transit-clj->str
                        {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/login
                         {:success true
                          :user    {:user/id 1 :user/name "Admin User" :user/role :admin}}})}
            {:status  200
             :headers {"Content-Type" "application/transit+json"}
             :session session
             :body    (transit/transit-clj->str
                        {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/login
                         {:success false
                          :error   "Invalid credentials"}})}))

        ;; Logout mutation - clears user from session
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/logout
        {:status  200
         :headers {"Content-Type" "application/transit+json"}
         :session nil                                       ; Clear the session
         :body    (transit/transit-clj->str
                    {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/logout
                     {:success true}})}

        ;; Get current user - returns user from session
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/get-current-user
        {:status  200
         :headers {"Content-Type" "application/transit+json"}
         :session session
         :body    (transit/transit-clj->str
                    {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/get-current-user
                     {:user (:user session)}})}

        ;; Protected action - only works if logged in
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/protected-action
        (if-let [user (:user session)]
          {:status  200
           :headers {"Content-Type" "application/transit+json"}
           :session session
           :body    (transit/transit-clj->str
                      {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/protected-action
                       {:success true
                        :message (str "Hello, " (:user/name user) "!")
                        :data    {:action-result 42}}})}
          {:status  200
           :headers {"Content-Type" "application/transit+json"}
           :session session
           :body    (transit/transit-clj->str
                      {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/protected-action
                       {:success false
                        :error   "Unauthorized - must be logged in"}})})

        ;; Increment counter in session (stateful session example)
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/increment-counter
        (let [new-count (inc (get session :counter 0))]
          {:status  200
           :headers {"Content-Type" "application/transit+json"}
           :session (assoc session :counter new-count)
           :body    (transit/transit-clj->str
                      {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/increment-counter
                       {:counter new-count}})})

        ;; Default - unknown mutation
        {:status  200
         :headers {"Content-Type" "application/transit+json"}
         :session session
         :body    (transit/transit-clj->str {})}))))

(defn make-ring-app
  "Create a Ring application with session middleware.
   Uses memory store for predictable testing behavior."
  []
  (let [session-store (memory-store)]
    (-> (make-api-handler)
      (wrap-session {:store        session-store
                     :cookie-name  "ring-session"
                     :cookie-attrs {:http-only true}}))))

;; =============================================================================
;; Fulcro Components and Mutations
;; =============================================================================

(defsc User [_ {:user/keys [id name role]}]
  {:query [:user/id :user/name :user/role]
   :ident :user/id}
  nil)

(defsc SessionRoot [_ {:session/keys [current-user counter logged-in? last-error]}]
  {:query         [:session/current-user :session/counter :session/logged-in? :session/last-error]
   :initial-state {:session/current-user nil
                   :session/counter      0
                   :session/logged-in?   false
                   :session/last-error   nil}}
  nil)

(defmutation login [{:keys [username password]}]
  (action [{:keys [state]}]
    ;; Optimistic: set logging-in state
    (swap! state assoc :session/logging-in? true :session/last-error nil))
  (remote [_] true)
  (ok-action [{:keys [state result]}]
    (let [body         (:body result)
          login-result (get body 'com.fulcrologic.fulcro.headless.loopback-remotes-spec/login)]
      (if (:success login-result)
        (swap! state merge
          {:session/current-user (:user login-result)
           :session/logged-in?   true
           :session/logging-in?  false})
        (swap! state merge
          {:session/last-error  (:error login-result)
           :session/logging-in? false}))))
  (error-action [{:keys [state]}]
    (swap! state merge
      {:session/last-error  "Network error"
       :session/logging-in? false})))

(defmutation logout [_]
  (action [{:keys [state]}]
    ;; Optimistic: clear user immediately
    (swap! state merge
      {:session/current-user nil
       :session/logged-in?   false}))
  (remote [_] true))

(defmutation get-current-user [_]
  (remote [_] true)
  (ok-action [{:keys [state result]}]
    (let [body        (:body result)
          user-result (get body 'com.fulcrologic.fulcro.headless.loopback-remotes-spec/get-current-user)]
      (when-let [user (:user user-result)]
        (swap! state merge
          {:session/current-user user
           :session/logged-in?   true})))))

(defmutation protected-action [_]
  (remote [_] true)
  (ok-action [{:keys [state result]}]
    (let [body          (:body result)
          action-result (get body 'com.fulcrologic.fulcro.headless.loopback-remotes-spec/protected-action)]
      (if (:success action-result)
        (swap! state assoc :session/last-action-result (:data action-result))
        (swap! state assoc :session/last-error (:error action-result))))))

(defmutation increment-counter [_]
  (action [{:keys [state]}]
    ;; Optimistic increment
    (swap! state update :session/counter (fnil inc 0)))
  (remote [_] true)
  (ok-action [{:keys [state result]}]
    (let [body           (:body result)
          counter-result (get body 'com.fulcrologic.fulcro.headless.loopback-remotes-spec/increment-counter)]
      ;; Sync with server counter
      (swap! state assoc :session/counter (:counter counter-result)))))

;; =============================================================================
;; Tests
;; =============================================================================

(specification "Ring session demo"
  (component "Login flow with memory session store"
    (let [ring-app (make-ring-app)
          remote   (ctr/fulcro-ring-remote ring-app :uri "/api")
          app      (ct/build-test-app {:root-class SessionRoot
                                       :remotes    {:remote remote}})]
      (behavior "initial state is logged out"
        (assertions
          "not logged in"
          (:session/logged-in? (rapp/current-state app)) => false
          "no current user"
          (:session/current-user (rapp/current-state app)) => nil))

      (behavior "login with valid credentials succeeds"
        (comp/transact! app [(login {:username "admin" :password "secret"})])
        (assertions
          "is now logged in"
          (:session/logged-in? (rapp/current-state app)) => true
          "current user is set"
          (get-in (rapp/current-state app) [:session/current-user :user/name]) => "Admin User"
          "no error"
          (:session/last-error (rapp/current-state app)) => nil))

      (behavior "session persists across requests"
        ;; Make another request - session should still have the user
        (comp/transact! app [(get-current-user)])
        (assertions
          "user still present from session"
          (get-in (rapp/current-state app) [:session/current-user :user/name]) => "Admin User"
          "still logged in"
          (:session/logged-in? (rapp/current-state app)) => true))

      (behavior "protected action works when logged in"
        (comp/transact! app [(protected-action)])
        (assertions
          "action succeeded"
          (get-in (rapp/current-state app) [:session/last-action-result :action-result]) => 42))

      (behavior "logout clears session"
        (comp/transact! app [(logout)])
        (assertions
          "no longer logged in"
          (:session/logged-in? (rapp/current-state app)) => false
          "current user cleared"
          (:session/current-user (rapp/current-state app)) => nil))

      (behavior "protected action fails after logout"
        (comp/transact! app [(protected-action)])
        (assertions
          "action failed with unauthorized error"
          (:session/last-error (rapp/current-state app)) => "Unauthorized - must be logged in"))))

  (component "Login with invalid credentials"
    (let [ring-app (make-ring-app)
          remote   (ctr/fulcro-ring-remote ring-app :uri "/api")
          app      (ct/build-test-app {:root-class SessionRoot
                                       :remotes    {:remote remote}})]
      (behavior "login fails with wrong password"
        (comp/transact! app [(login {:username "admin" :password "wrong"})])
        (assertions
          "not logged in"
          (:session/logged-in? (rapp/current-state app)) => false
          "error message set"
          (:session/last-error (rapp/current-state app)) => "Invalid credentials"))))

  (component "Session counter (stateful session)"
    (let [ring-app (make-ring-app)
          remote   (ctr/fulcro-ring-remote ring-app :uri "/api")
          app      (ct/build-test-app {:root-class SessionRoot
                                       :remotes    {:remote remote}})]
      (behavior "counter increments across requests"
        (comp/transact! app [(increment-counter)])
        (assertions
          "counter is 1 after first increment"
          (:session/counter (rapp/current-state app)) => 1)

        (comp/transact! app [(increment-counter)])
        (assertions
          "counter is 2 after second increment"
          (:session/counter (rapp/current-state app)) => 2)

        (comp/transact! app [(increment-counter)])
        (comp/transact! app [(increment-counter)])
        (comp/transact! app [(increment-counter)])
        (assertions
          "counter is 5 after five total increments"
          (:session/counter (rapp/current-state app)) => 5))))

  (component "Session isolation between apps"
    (let [ring-app (make-ring-app)
          remote1  (ctr/fulcro-ring-remote ring-app :uri "/api")
          remote2  (ctr/fulcro-ring-remote ring-app :uri "/api")
          app1     (ct/build-test-app {:root-class SessionRoot :remotes {:remote remote1}})
          app2     (ct/build-test-app {:root-class SessionRoot :remotes {:remote remote2}})]
      (behavior "sessions are isolated between different remotes"
        ;; Login on app1
        (comp/transact! app1 [(login {:username "admin" :password "secret"})])
        (assertions
          "app1 is logged in"
          (:session/logged-in? (rapp/current-state app1)) => true)

        ;; app2 should not be logged in (different session)
        (comp/transact! app2 [(get-current-user)])
        (assertions
          "app2 is not logged in"
          (:session/logged-in? (rapp/current-state app2)) => false))))

  (component "Cookie-based session verification"
    (let [ring-app (make-ring-app)
          remote   (ctr/fulcro-ring-remote ring-app :uri "/api")
          app      (ct/build-test-app {:root-class SessionRoot
                                       :remotes    {:remote remote}})]
      (behavior "remote state contains session cookie after login"
        (comp/transact! app [(login {:username "admin" :password "secret"})])
        ;; The remote should have a session cookie stored
        (let [state @(:state remote)]
          (assertions
            "cookies are stored"
            (some? (:cookies state)) => true)))))

  (component "Multiple users scenario"
    (let [ring-app     (make-ring-app)
          admin-remote (ctr/fulcro-ring-remote ring-app :uri "/api")
          guest-remote (ctr/fulcro-ring-remote ring-app :uri "/api")
          admin-app    (ct/build-test-app {:root-class SessionRoot :remotes {:remote admin-remote}})
          guest-app    (ct/build-test-app {:root-class SessionRoot :remotes {:remote guest-remote}})]
      (behavior "admin can access protected resources, guest cannot"
        ;; Admin logs in
        (comp/transact! admin-app [(login {:username "admin" :password "secret"})])

        ;; Admin accesses protected resource
        (comp/transact! admin-app [(protected-action)])
        (assertions
          "admin got the protected data"
          (get-in (rapp/current-state admin-app) [:session/last-action-result :action-result]) => 42)

        ;; Guest tries to access protected resource (not logged in)
        (comp/transact! guest-app [(protected-action)])
        (assertions
          "guest got unauthorized error"
          (:session/last-error (rapp/current-state guest-app)) => "Unauthorized - must be logged in")))))

;; =============================================================================
;; Additional test for direct session option
;; =============================================================================

(defn make-simple-api-handler
  "Create a simpler API handler that reads session directly from request.
   This handler does NOT use Ring's wrap-session middleware, making it
   suitable for testing the :session option of fulcro-ring-remote."
  []
  (fn [{:keys [body session]}]
    (let [body-str     (if (string? body) body (slurp body))
          eql          (transit/transit-str->clj body-str)
          request      (first eql)
          mutation-sym (when (seq? request) (first request))]
      (case mutation-sym
        com.fulcrologic.fulcro.headless.loopback-remotes-spec/get-current-user
        {:status  200
         :headers {"Content-Type" "application/transit+json"}
         :body    (transit/transit-clj->str
                    {'com.fulcrologic.fulcro.headless.loopback-remotes-spec/get-current-user
                     {:user (:user session)}})}
        ;; Default
        {:status  200
         :headers {"Content-Type" "application/transit+json"}
         :body    (transit/transit-clj->str {})}))))

(specification "Direct session option (bypassing cookies)"
  (component "Initial session via :session option"
    ;; Note: This test uses a simple handler WITHOUT wrap-session middleware.
    ;; When using Ring's wrap-session with a memory store, the session must
    ;; be established through the cookie flow. The :session option is useful
    ;; for handlers that read session directly from the request map.
    (let [ring-handler (make-simple-api-handler)
          ;; Start with an already-established session
          remote       (ctr/fulcro-ring-remote ring-handler
                         :uri "/api"
                         :session {:user {:user/id 99 :user/name "Pre-Authed User" :user/role :user}})
          app          (ct/build-test-app {:root-class SessionRoot
                                           :remotes    {:remote remote}})]
      (behavior "can start with pre-populated session"
        (comp/transact! app [(get-current-user)])
        (assertions
          "user from initial session is retrieved"
          (get-in (rapp/current-state app) [:session/current-user :user/name]) => "Pre-Authed User"
          "is logged in"
          (:session/logged-in? (rapp/current-state app)) => true)))))

;; =============================================================================
;; End-to-end remote behavior (response data reaching client state)
;; =============================================================================

(defsc RemoteRoot [_ _]
  {:query         [{:current-user (comp/get-query User)}]
   :initial-state {}}
  nil)

(defmutation rename-user [_]
  (remote [env] (m/returning env User)))

(defmutation record-outcome [_]
  (remote [_] true)
  (ok-action [{:keys [state result]}]
    (swap! state update :outcomes (fnil conj []) [:ok (:status-code result)]))
  (error-action [{:keys [state result]}]
    (swap! state update :outcomes (fnil conj []) [:error (:status-code result)])))

(defmutation load-user-on-ok [_]
  (remote [_] true)
  (ok-action [{:keys [app]}]
    (df/load! app :current-user User)))

(def user-query [{:current-user [:user/id :user/name :user/role]}])

(defmutation throwing-ok [_]
  (remote [_] true)
  (ok-action [_] (throw (ex-info "bug in application ok-action" {}))))

(defn- test-app [remote]
  (ct/build-test-app {:root-class RemoteRoot :remotes {:remote remote}}))

(defn- current-user-name [app]
  (let [state (rapp/current-state app)]
    (get-in state (conj (:current-user state) :user/name))))

(defn- outcomes [app] (:outcomes (rapp/current-state app)))

(specification "mock-remote (end to end)"
  (component "matching by mutation symbol"
    (let [app (test-app (ctr/mock-remote {`rename-user {`rename-user {:user/id 5 :user/name "Mocked"}}}))]
      (comp/transact! app [(rename-user {:user/id 5})])
      (assertions
        "merges the canned body of a mutation that has a returning join"
        (get-in (rapp/current-state app) [:user/id 5 :user/name]) => "Mocked")))

  (component "matching by exact EQL"
    (let [app (test-app (ctr/mock-remote {user-query {:current-user {:user/id 1 :user/name "Exact"}}}))]
      (df/load! app :current-user User)
      (assertions
        "merges the canned body for the exact query into state"
        (current-user-name app) => "Exact")))

  (component "the :default key"
    (let [app (test-app (ctr/mock-remote {:default {:current-user {:user/id 2 :user/name "Default key"}}}))]
      (df/load! app :current-user User)
      (assertions
        "merges the :default body for an unmatched request"
        (current-user-name app) => "Default key")))

  (component ":default-response option"
    (let [app (test-app (ctr/mock-remote {} :default-response {:current-user {:user/id 3 :user/name "Fallback"}}))]
      (df/load! app :current-user User)
      (assertions
        "merges the default response for an unmatched request"
        (current-user-name app) => "Fallback"))))

(specification "failing-remote (end to end)"
  (component "always failing"
    (let [app (test-app (ctr/failing-remote :status-code 503 :error-message "down"))]
      (comp/transact! app [(record-outcome {})])
      (assertions
        "runs the error path with the configured status code"
        (outcomes app) => [[:error 503]])))

  (component "fail-after"
    (let [app (test-app (ctr/failing-remote
                          :fail-after 2
                          :delegate (ctr/sync-remote (constantly {}))))]
      (dotimes [_ 3] (comp/transact! app [(record-outcome {})]))
      (assertions
        "succeeds for the first N requests and runs the error path for request N+1"
        (outcomes app) => [[:ok 200] [:ok 200] [:error 500]]))))

(specification "ring-remote (end to end)"
  (component "200 response"
    (let [app (test-app (ctr/ring-remote (fn [_] {:status 200
                                                  :body   (pr-str {:current-user {:user/id 1 :user/name "Ring"}})})))]
      (df/load! app :current-user User)
      (assertions
        "decodes the EDN body and merges it into state"
        (current-user-name app) => "Ring")))

  (component "non-200 response"
    (let [app (test-app (ctr/ring-remote (fn [_] {:status 403 :body "Forbidden"})))]
      (comp/transact! app [(record-outcome {})])
      (assertions
        "runs the error path with the handler's status code"
        (outcomes app) => [[:error 403]]))))

(specification "sync-remote (end to end)"
  (component "transform-response"
    (let [app (test-app (ctr/sync-remote
                          (fn [_] {:current-user {:user/id 1 :user/name "raw"}})
                          :transform-response #(assoc-in % [:current-user :user/name] "transformed")))]
      (df/load! app :current-user User)
      (assertions
        "merges the transformed response into state"
        (current-user-name app) => "transformed")))

  (component "on-error"
    (let [app (test-app (ctr/sync-remote
                          (fn [_] (throw (ex-info "handler failed" {})))
                          :on-error (fn [e _eql] {:status-code 503 :body {} :error (ex-message e)})))]
      (comp/transact! app [(record-outcome {})])
      (assertions
        "delivers the on-error result, so the error path sees its status code"
        (outcomes app) => [[:error 503]])))

  (component "a result-handler that throws"
    (let [calls  (atom [])
          remote (ctr/sync-remote (constantly {:ok true}))]
      (try
        ((:transmit! remote) remote {::txn/ast            (eql/query->ast [:x])
                                     ::txn/result-handler (fn [result]
                                                            (swap! calls conj (:status-code result))
                                                            (throw (ex-info "merge failed" {})))})
        (catch Exception _ nil))
      (assertions
        "is called exactly once, with the real response (not a synthetic 500)"
        @calls => [200])))

  (component "an ok-action that throws"
    (let [{:keys [remote recordings]} (ctr/recording-remote :delegate (ctr/sync-remote (constantly {})))
          app (test-app remote)]
      (comp/transact! app [(throwing-ok {})])
      (assertions
        "results in a single 200 response being delivered"
        (mapv (comp :status-code :response) @recordings) => [200]))))

(specification "fulcro-ring-remote (end to end)"
  (let [received (atom nil)
        handler  (fn [{:keys [body]}]
                   (reset! received (transit/transit-str->clj (slurp body)))
                   {:status 200
                    :body   (transit/transit-clj->str {:current-user {:user/id 4 :user/name "Transit"}})})
        app      (test-app (ctr/fulcro-ring-remote handler))]
    (df/load! app :current-user User)
    (assertions
      "sends the EQL transit-encoded to the handler"
      @received => user-query
      "decodes the transit response and merges it into state"
      (current-user-name app) => "Transit"))

  (component "a result-handler that throws"
    (let [calls  (atom [])
          remote (ctr/fulcro-ring-remote (fn [_] {:status 200 :body (transit/transit-clj->str {})}))]
      (try
        ((:transmit! remote) remote {::txn/ast            (eql/query->ast [:x])
                                     ::txn/result-handler (fn [result]
                                                            (swap! calls conj (:status-code result))
                                                            (throw (ex-info "merge failed" {})))})
        (catch Exception _ nil))
      (assertions
        "is called exactly once, with the real response (not a synthetic 500)"
        @calls => [200]))))

(pc/defresolver current-user-resolver [env _]
  {::pc/output [{:current-user [:user/id :user/name]}]}
  {:current-user {:user/id 7 :user/name (:user-name env "Pathom")}})

(def pathom-parser
  (p/parser {::p/env     {::p/reader [p/map-reader pc/reader2 pc/open-ident-reader]}
             ::p/mutate  pc/mutate
             ::p/plugins [(pc/connect-plugin {::pc/register [current-user-resolver]})]}))

(def async-pathom-parser
  (p/async-parser {::p/env     {::p/reader [p/map-reader pc/async-reader2 pc/open-ident-reader]}
                   ::p/mutate  pc/mutate-async
                   ::p/plugins [(pc/connect-plugin {::pc/register [current-user-resolver]})]}))

(specification "pathom-remote (end to end)"
  (component "synchronous parser"
    (let [app (test-app (ctr/pathom-remote pathom-parser :env-fn (fn [] {:user-name "From env"})))]
      (df/load! app :current-user User)
      (assertions
        "resolves the query with the env-fn environment and merges the result into state"
        (current-user-name app) => "From env")))

  (component "an env-fn that returns nil"
    (let [app (test-app (ctr/pathom-remote pathom-parser :env-fn (fn [] nil)))]
      (df/load! app :current-user User)
      (assertions
        "still calls the parser with an env (nil) and the query, and merges the result into state"
        (current-user-name app) => "Pathom")))

  (component "async parser"
    (let [app (test-app (ctr/pathom-remote async-pathom-parser :env-fn (fn [] {}) :async? true))]
      (df/load! app :current-user User)
      (assertions
        "waits for the channel result and merges it into state"
        (current-user-name app) => "Pathom"))))

(specification "delayed-remote"
  (component "a request queued while results are being delivered"
    (let [remote (ctr/delayed-remote
                   (ctr/sync-remote (fn [eql]
                                      (if (= eql user-query)
                                        {:current-user {:user/id 1 :user/name "Loaded later"}}
                                        {}))))
          app    (test-app remote)]
      (comp/transact! app [(load-user-on-ok {})])
      (ctr/deliver-results! remote)
      (let [name-after-first (current-user-name app)]
        (ctr/deliver-results! remote)
        (assertions
          "stays pending through the delivery that triggered it"
          name-after-first => nil
          "is delivered by the next deliver-results!"
          (current-user-name app) => "Loaded later"))))

  (component "abort!"
    (let [remote (ctr/delayed-remote
                   (ctr/sync-remote (fn [eql]
                                      (let [k (first (keys (first eql)))]
                                        {k {:user/id (if (= k :a-user) 1 2) :user/name (name k)}}))))
          app    (test-app remote)]
      (df/load! app :a-user User {:abort-id :a})
      (df/load! app :b-user User {:abort-id :b})
      (rapp/abort! app :a)
      (ctr/deliver-results! remote)
      (let [state (rapp/current-state app)]
        (assertions
          "cancels the request with the matching abort id"
          (:a-user state) => nil
          "still delivers requests with other abort ids"
          (:b-user state) => [:user/id 2])))))

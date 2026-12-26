(ns dev.arkaitz.web-base.server-test
  "One real Jetty, on port 0, through the assembled handler. Every request has
  a timeout and the server is stopped in a finally: a hang is never a result."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.tools.logging.test :as lt]
            [dev.arkaitz.web-base :as wb]
            [dev.arkaitz.web-base.server :as server]
            [dev.arkaitz.web-base.session :as session]
            [dev.arkaitz.web-base.testing :as testing]
            [ring.adapter.jetty :as jetty])
  (:import [clojure.lang ExceptionInfo]
           [java.io IOException]
           [java.net ConnectException URI]
           [java.net.http HttpClient HttpClient$Redirect HttpClient$Version HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers HttpTimeoutException]
           [java.time Duration]
           [org.eclipse.jetty.server Server ServerConnector]
           [org.eclipse.jetty.server.handler GracefulHandler]
           [org.eclipse.jetty.util.component LifeCycle]
           [org.eclipse.jetty.util.thread QueuedThreadPool]))

(def ^:private KEY "AAECAwQFBgcICQoLDA0ODw==")
(def ^:private id-pattern #"[A-Za-z0-9_-]{16}")

(def ^:private app
  (wb/handler {:routes     [["/me"    {:get (fn [r] {:status 200 :body (pr-str (:session r))})}]
                            ["/login" {:post (fn [_] (session/rotate {:status 200 :body "in"} {:user "ann"}))}]]
               :session    {:key KEY :cookie-attrs {:secure false}}
               :static     {:root "public"}
               :csrf       false}))

(def ^:private client
  (-> (HttpClient/newBuilder)
      (.version HttpClient$Version/HTTP_1_1)
      (.followRedirects HttpClient$Redirect/NEVER)
      (.connectTimeout (Duration/ofSeconds 5))
      (.build)))

(defn- http [port method path & headers]
  (let [builder (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                    (.timeout (Duration/ofSeconds 5))
                    (.method method (HttpRequest$BodyPublishers/noBody)))]
    (doseq [[k v] (partition 2 headers)] (.header builder k v))
    (let [response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      {:status  (.statusCode response)
       :body    (.body response)
       :headers (into {} (map (fn [[k v]] [k (vec v)])) (.map (.headers response)))})))

(deftest server-start-binds-a-real-port-round-trips-http-and-stop-refuses-connections
  ;; Under a future with a deadline: a start that joined would be a red here,
  ;; never a hang of the whole run.
  (let [handle (deref (future (server/start app {:port 0})) 10000 ::timeout)
        port   (:port handle)]
    (is (map? handle) "start returned a handle within the deadline")
    (try
      (is (= #{:server :port} (set (keys handle))))
      (is (instance? Server (:server handle)))
      (is (pos-int? port))
      (is (= port (.getLocalPort ^ServerConnector (first (.getConnectors ^Server (:server handle)))))
          "the port is the connector's, not the option's — port 0 proves it")
      (let [login  (http port "POST" "/login")
            ;; The client's response map is not a Ring request: only the header value is borrowed.
            cookie (get-in (testing/with-cookies {} login) [:headers "cookie"])]
        (is (= [200 "in"] [(:status login) (:body login)]))
        (is (some? cookie) "a session cookie came over the wire")
        (let [me (http port "GET" "/me" "Cookie" cookie)]
          (is (= [200 "{:user \"ann\"}"] [(:status me) (:body me)]) "the cookie round-trips through a real socket")
          (is (re-matches id-pattern (str (first (get-in me [:headers "x-request-id"])))) "X-Request-Id over the wire")))
      (let [asset (http port "GET" "/host.txt")]
        (is (= [200 "HOST-ASSET\n" ["nosniff"]] [(:status asset) (:body asset) (get-in asset [:headers "x-content-type-options"])])
            "a static asset with the security headers"))
      (is (= 404 (:status (http port "GET" "/nope"))))
      (finally
        (when (map? handle) (server/stop handle))))
    (is (= :refused (try (http port "GET" "/me") (catch ConnectException _ :refused)))
        "after stop the port refuses connections")))

(deftest start-never-joins--a-host-asking-for-join-still-gets-its-handle-back
  (let [seen   (atom nil)
        real   jetty/run-jetty
        handle (with-redefs [jetty/run-jetty (fn [handler options] (reset! seen options) (real handler options))]
                 (deref (future (server/start app {:port 0 :join? true})) 10000 ::timeout))]
    (try
      (is (map? handle) "start returned instead of joining")
      (is (false? (:join? @seen)) "run-jetty was told not to join")
      (finally
        (when (map? handle) (server/stop handle))))))

;; --- the stop window ---------------------------------------------------------------
;;
;; Measured on Jetty 12.1.8, and the reason for each shape below: a request cut while
;; parked is seen by the client as an IOException only on a POST — HttpClient retries an
;; idempotent GET against the port that has just closed; a new connection may still be
;; answered for some tens of milliseconds after stop begins, so refusal is polled for,
;; each attempt a fresh client and a fresh TCP connect; and stop's duration is no witness
;; of waiting, because stopping a platform thread pool under a parked handler takes
;; ~2.5 s with no window at all (virtual threads, the default since 0.9.0, stop in ms). The only derived bound on it is the upper one: less than the default
;; window, when a shorter one was asked for.

(defn- until
  "Polls `pred` every 10 ms; answers whether it held within `ms` — a hang guard."
  [ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 10) (recur))))))

(defn- parking-app
  "`/park` blocks until `release` is delivered, recording how it ended in `trace`; a
  stop whose window closes interrupts it."
  [entered release trace]
  (fn [{:keys [uri]}]
    (if (= uri "/park")
      (let [_       (deliver entered true)
            outcome (try (deref release) :released (catch InterruptedException _ :interrupted))]
        (swap! trace conj [:handler outcome])
        {:status 200 :body "done"})
      {:status 200 :body "fast"})))

(defn- post-park
  "The parked POST, as a value: `[status body]`, or the Throwable the client got."
  [port]
  (try (let [r (http port "POST" "/park")] [(:status r) (:body r)])
       (catch Throwable t t)))

(defn- fresh-get
  "One GET on a client of its own — a new TCP connection, never a kept-alive one."
  [port]
  (let [c (-> (HttpClient/newBuilder) (.version HttpClient$Version/HTTP_1_1)
              (.connectTimeout (Duration/ofSeconds 2)) (.build))]
    (try (let [r (.send c (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/fast")))
                              (.timeout (Duration/ofSeconds 5)) (.build))
                        (HttpResponse$BodyHandlers/ofString))]
           [(.statusCode r) (.body r)])
         (catch ConnectException _ :refused))))

(defn- answers-until-refused
  "What fresh connections got until one was refused, within a 5 s guard the pass
  criterion does not depend on: `[answers :refused]`, or `[answers :still-open]`."
  [port]
  (let [deadline (+ (System/currentTimeMillis) 5000)]
    (loop [answers []]
      (let [a (fresh-get port)]
        (cond (= :refused a)                           [answers :refused]
              (> (System/currentTimeMillis) deadline)  [(conj answers a) :still-open]
              :else                                    (recur (conj answers a)))))))

(defn- cut? [x] (and (instance? IOException x) (not (instance? HttpTimeoutException x))))

(deftest a-request-in-flight-finishes-with-200-while-new-connections-are-refused-and-stop-waits-for-it
  (let [entered (promise) release (promise) trace (atom [])
        handle  (server/start (parking-app entered release trace) {:port 0})
        port    (:port handle)]
    (try
      (is (= [200 "fast"] (fresh-get port)) "precondition: the port answers before stop")
      (is (= 10000 (.getStopTimeout ^Server (:server handle))) "the default window, the base's declared policy, is in force")
      (lt/with-log
        (let [response (future (post-park port))
              _        (is (true? (deref entered 5000 ::timeout)) "precondition: a request is in flight")
              stopping (future (let [r (try (server/stop handle) (catch Throwable t t))] (swap! trace conj :stop-returned) r))
              [answers outcome] (answers-until-refused port)]
          (is (= :refused outcome) (str "new connections are refused while the request drains, got " (last answers)))
          ;; Jetty's graceful handler starts refusing a moment before the connector closes,
          ;; so a connection accepted in between is answered 503 (measured: 2 runs in 40).
          ;; Whatever answered did so whole — served before the drain began, or refused by it
          ;; — and never served again once it had refused.
          (is (re-matches #"(200 )*(503 )*" (apply str (map #(str (first %) " ") answers)))
              (str "before the connector closed, whole 200s and then only 503s: " (mapv first answers)))
          (is (every? #(or (= [200 "fast"] %) (= 503 (first %))) answers)
              (str "a 200 is the handler's own answer: " (mapv first answers)))
          ;; Not the witness of waiting on its own — a window of 0 is still pending here,
          ;; stopping the pool under a parked handler — the 200 and the trace below are.
          (is (= ::pending (deref stopping 0 ::pending)) "stop is still pending while the request is in flight")
          (deliver release true)
          (is (= [200 "done"] (deref response 10000 ::timeout))
              "the request parked when stop began finished with its 200 — a cut would be an IOException")
          (is (nil? (deref stopping 30000 ::timeout)) "stop returned nil once it had drained")
          (is (= [[:handler :released] :stop-returned] @trace) "and only after the handler finished")
          (is (= [] (lt/the-log)) "a window that sufficed warns of nothing")))
      (is (.isStopped ^Server (:server handle)) "the server is stopped")
      (finally
        (deliver release true)
        (server/stop handle)))))

(defn- outliving-the-window
  "A parked request and a stop with `window`, the handler never released until the end:
  what the client got, what stop returned, how long it took, the log, and the handle."
  [window]
  (let [entered (promise) release (promise) trace (atom [])
        handle  (server/start (parking-app entered release trace) {:port 0 :stop-timeout-ms window})
        port    (:port handle)]
    (try
      (let [in-force (.getStopTimeout ^Server (:server handle))
            response (future (post-park port))
            parked   (deref entered 5000 ::timeout)]
        (lt/with-log
          (let [t0       (System/currentTimeMillis)
                stopping (future (try (server/stop handle) (catch Throwable t t)))
                stopped  (deref stopping 30000 ::timeout)
                elapsed  (- (System/currentTimeMillis) t0)]
            {:in-force in-force :parked parked :stopped stopped :elapsed elapsed
             :response (deref response 10000 ::timeout)
             :log (mapv (juxt :level (comp str :logger-ns) :throwable :message) (lt/the-log))
             :server (:server handle) :port port :trace trace})))
      (finally
        (deliver release true)
        (server/stop handle)))))

(defn- raw-get
  "A GET written on `socket` by hand, so it goes over that connection and no other:
  the status line, or the name of what the read threw."
  [^java.net.Socket socket path]
  (let [w (java.io.PrintWriter. (.getOutputStream socket) true)
        r (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream socket)))]
    (.print w (str "GET " path " HTTP/1.1\r\nHost: localhost\r\n\r\n"))
    (.flush w)
    (try (let [status (.readLine r)]
           (loop [] (let [l (.readLine r)] (when (and l (not= "" l)) (recur))))
           status)
         (catch Exception e (.getName (class e))))))

(deftest a-request-on-a-connection-already-open-while-draining-is-answered-503-not-served
  (let [entered (promise) release (promise) trace (atom [])
        handle  (server/start (parking-app entered release trace) {:port 0})
        port    (:port handle)]
    (with-open [kept (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 10000))]
      (try
        (is (= "HTTP/1.1 200 OK" (raw-get kept "/fast")) "precondition: the kept-alive connection is served")
        (let [response (future (post-park port))
              _        (is (true? (deref entered 5000 ::timeout)) "precondition: a request is in flight")
              stopping (future (server/stop handle))]
          (is (= :refused (second (answers-until-refused port))) "precondition: the drain has begun")
          (is (= "HTTP/1.1 503 Service Unavailable" (raw-get kept "/fast"))
              "a request on a connection opened before stop is refused with a 503, not served while the server drains")
          (deliver release true)
          (is (= [200 "done"] (deref response 10000 ::timeout)) "while the one in flight still finishes")
          (is (nil? (deref stopping 30000 ::timeout))))
        (finally
          (deliver release true)
          (server/stop handle))))))

(deftest a-request-that-outlives-the-window-is-cut-stop-returns-nil-and-warns-once
  (let [{:keys [in-force parked stopped elapsed response log server port trace]} (outliving-the-window 1000)]
    (is (= 1000 in-force) "the window asked for is the one in force")
    (is (true? parked) "precondition: a request was in flight")
    (is (nil? stopped) (str "stop swallowed the window running out and returned nil, got " (pr-str stopped)))
    (is (< elapsed 10000) (str "stop took " elapsed " ms, less than the default window: the option was honoured"))
    (is (cut? response) (str "the request that outlived the window was cut, got " (pr-str response)))
    (is (= [[:warn "dev.arkaitz.web-base.server" nil
             "requests still running when the stop window closed were cut (:stop-timeout-ms)"]]
           log)
        "exactly one WARN says so")
    (is (not (.isRunning ^Server server)) "the server is down")
    (is (.isStopped ^LifeCycle (.getThreadPool ^Server server)) "its threads are gone")
    (is (until 5000 #(= [[:handler :interrupted]] @trace))
        (str "and the handler was interrupted, not left running after stop returned: " (pr-str @trace)))
    (is (= :refused (fresh-get port)) "and its port refuses")))

(deftest stop-timeout-ms-zero-does-not-wait-for-a-parked-request-and-warns-nothing
  ;; "At once" is not a number: stopping a platform pool under a parked handler takes ~2.5 s.
  ;; A missing setStopTimeout is also a window of 0, so this row cannot catch it; the
  ;; two tests above do.
  (let [{:keys [in-force parked stopped elapsed response log server port trace]} (outliving-the-window 0)]
    (is (= 0 in-force) "a window of 0 is in force")
    (is (true? parked) "precondition: a request was in flight")
    (is (nil? stopped) (str "stop returned nil, got " (pr-str stopped)))
    (is (< elapsed 10000) (str "stop took " elapsed " ms, less than the default window: 0 was not read as absent"))
    (is (cut? response) (str "the parked request was cut, got " (pr-str response)))
    (is (= [] log) "no window, so nothing ran out and nothing is logged")
    (is (.isStopped ^Server server) "the server is stopped")
    (is (until 5000 #(= [[:handler :interrupted]] @trace))
        (str "and the handler was interrupted, not left running after stop returned: " (pr-str @trace)))
    (is (= :refused (fresh-get port)) "and its port refuses")))

(deftest stop-timeout-ms-outside-0-to-max-int-is-refused-naming-the-key-before-anything-opens
  (let [calls (atom 0)]
    (with-redefs [jetty/run-jetty (fn [& _] (swap! calls inc) (throw (IllegalStateException. "never reached")))]
      (doseq [bad [-1 1.5 "1000" 2147483648]]
        (is (= {:config-key [:stop-timeout-ms] :value bad}
               (try (server/start app {:port 0 :stop-timeout-ms bad}) ::started
                    (catch ExceptionInfo e (ex-data e))))
            (str (pr-str bad) " is refused naming [:stop-timeout-ms]"))))
    (is (= 0 @calls) "refused before Jetty was reached"))
  (doseq [[given in-force] [[nil 10000] [2147483647 2147483647]]]
    (let [handle (try (server/start app {:port 0 :stop-timeout-ms given})
                      (catch ExceptionInfo e (ex-data e)))]
      (is (instance? Server (:server handle)) (str (pr-str given) " is accepted, got " (pr-str handle)))
      (when (instance? Server (:server handle))
        (try
          (is (= in-force (.getStopTimeout ^Server (:server handle)))
              (str (pr-str given) " puts " in-force " in force"))
          (finally
            (is (nil? (deref (future (server/stop handle)) 5000 ::timeout))
                "and with nothing in flight stop does not wait out the window")))))))

(deftest a-host-configurator-runs-once-after-the-bases-on-the-server-in-the-handle
  (let [seen   (atom [])
        handle (server/start app {:port 0 :stop-timeout-ms 4242
                                  :configurator (fn [s] (swap! seen conj {:handler (class (.getHandler ^Server s))
                                                                          :window  (.getStopTimeout ^Server s)
                                                                          :server  s}))})]
    (try
      (is (= 1 (count @seen)) "the host's configurator ran once")
      (is (= [GracefulHandler 4242] ((juxt :handler :window) (first @seen)))
          "after the base's: it saw the graceful handler and the window already in place")
      (is (identical? (:server (first @seen)) (:server handle)) "on the server the handle holds")
      (finally
        (server/stop handle)))))

(deftest a-stop-failure-that-is-not-the-window-running-out-reaches-the-caller
  (let [s (proxy [Server] [] (doStop [] (proxy-super doStop) (throw (IllegalStateException. "boom"))))]
    (.start s)
    (is (.isRunning s) "precondition: started, or stop returns without calling doStop")
    (is (thrown-with-msg? IllegalStateException #"^boom$" (server/stop {:server s}))
        "only the window running out is swallowed")
    (is (not (.isRunning s)))))

;; --- the threads a request runs on ------------------------------------------------

(defn- who-app [{:keys [uri]}]
  (if (= uri "/who")
    {:status 200 :body (pr-str [(.isVirtual (Thread/currentThread)) (.getName (Thread/currentThread))])}
    {:status 404 :body ""}))

(defn- who-answers
  "Sixteen concurrent GETs of /who: contention is where a platform thread could slip in."
  [port]
  (mapv #(read-string (:body (deref % 10000 {:body "[:timeout nil]"})))
        (doall (repeatedly 16 #(future (http port "GET" "/who"))))))

(defn- with-server [options f]
  (let [handle (server/start who-app (assoc options :port 0))]
    (try (f handle (.getThreadPool ^Server (:server handle)))
         (finally (server/stop handle)))))

(deftest the-handler-runs-on-a-virtual-thread-by-default--false-restores-platform-threads-and-a-host-pool-is-used-as-given
  (with-server {}
    (fn [{:keys [port]} pool]
      (let [answers (who-answers port)]
        (is (= {true 16} (frequencies (map first answers))) (str "by default every request ran on a virtual thread, got " (frequencies answers)))
        (is (some? (.getVirtualThreadsExecutor ^QueuedThreadPool pool)) "on a pool with a virtual-thread executor"))))
  (with-server {:virtual-threads? false}
    (fn [{:keys [port]} pool]
      (is (= {false 16} (frequencies (map first (who-answers port)))) ":virtual-threads? false runs on ring's platform threads")
      (is (nil? (.getVirtualThreadsExecutor ^QueuedThreadPool pool)) "on a pool without the executor")))
  (let [host (doto (QueuedThreadPool. 20) (.setName "host-qtp"))]
    (with-server {:thread-pool host}
      (fn [{:keys [port]} pool]
        (let [answers (who-answers port)]
          (is (identical? host pool) ":thread-pool is used as given: the server's pool is the host's object")
          (is (= {false 16} (frequencies (map first answers))) "on its platform threads")
          (is (every? #(str/starts-with? (second %) "host-qtp-") answers) (str "the host's, by name: " (mapv second answers)))))))
  (let [host (QueuedThreadPool. 20)]
    (with-server {:thread-pool host :virtual-threads? false}
      (fn [_ pool] (is (identical? host pool) "false beside a host pool is accepted, and the host's pool stands"))))
  ;; A host pool with a virtual executor of the host's: stop must leave that executor
  ;; alone, or a host sharing it — Jetty's JVM-wide default, say — loses it everywhere.
  (let [executor (org.eclipse.jetty.util.VirtualThreads/getNamedVirtualThreadsExecutor "host-vt-")
        host     (doto (QueuedThreadPool. 20) (.setVirtualThreadsExecutor executor))]
    (with-server {:thread-pool host} (fn [_ pool] (is (identical? host pool))))
    (is (not (.isShutdown ^java.util.concurrent.ExecutorService executor)) "stop left the host's executor running")
    (let [ran (promise)]
      (.execute ^java.util.concurrent.Executor executor #(deliver ran true))
      (is (true? (deref ran 5000 ::timeout)) "and it still runs a task"))))

(defn- park-more-than-threads
  "32 POSTs parked in the handler of a server with 8 threads, each on a connection of its
  own, and a probe on a new connection. Answers what the test observes."
  [options]
  (let [entered (atom 0)
        release (promise)
        trace   (atom [])
        app     (fn [{:keys [uri]}]
                  (if (= uri "/park")
                    (do (swap! entered inc) @release {:status 200 :body "done"})
                    {:status 200 :body "fast"}))
        handle  (server/start app (merge {:port 0 :max-threads 8 :min-threads 8 :acceptor-threads 1 :selector-threads 1} options))
        port    (:port handle)
        pool    (.getThreadPool ^Server (:server handle))
        conn    ^ServerConnector (first (.getConnectors ^Server (:server handle)))
        parked  (doall (for [_ (range 32)]
                         (future (let [c (-> (HttpClient/newBuilder) (.version HttpClient$Version/HTTP_1_1) (.build))]
                                   (try (let [r (.send c (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/park")))
                                                             (.timeout (Duration/ofSeconds 20))
                                                             (.POST (HttpRequest$BodyPublishers/noBody)) (.build))
                                                       (HttpResponse$BodyHandlers/ofString))]
                                          [(.statusCode r) (.body r)])
                                        (catch Throwable t t))))))]
    {:entered entered :release release :trace trace :handle handle :port port :pool pool :parked parked
     :capacity (- (.getMaxThreads ^QueuedThreadPool pool) (.getAcceptors conn) (.getSelectorCount (.getSelectorManager conn)))}))

(deftest with-more-requests-parked-than-threads-a-new-connection-is-answered-before-they-are-released--and-not-on-platform-threads
  ;; A request parked in the handler stands in for one waiting on a full database pool.
  ;; The pass criterion is ORDER: the probe answered while the 32 are still parked. The
  ;; 5 and 10 s derefs are hang guards; the control's 1000 ms is declared policy — the
  ;; virtual probe answers in about 3 ms (measured 2026-09-28), 300 times inside it.
  (let [{:keys [entered release trace handle port parked]} (park-more-than-threads {})]
    (try
      (is (until 5000 #(= 32 @entered))
          (str "witness: 32 requests parked at once on 8 threads — the pool's threads are not what they hold; entered=" @entered))
      (let [probe (future (let [r (fresh-get port)] (swap! trace conj :probe-answered) r))]
        (is (= [200 "fast"] (deref probe 5000 ::timeout)) "a new connection is answered while 32 requests are parked")
        (is (not (realized? release)) "witness: before anything was released"))
      (deliver release true)
      (swap! trace conj :released)
      (is (= [:probe-answered :released] @trace) "in that order")
      (is (every? #(= [200 "done"] %) (map #(deref % 10000 ::timeout) parked)) "and every parked request finished")
      (finally (deliver release true) (server/stop handle))))
  (let [{:keys [entered release trace handle port pool parked capacity]} (park-more-than-threads {:virtual-threads? false})]
    (try
      (is (= 6 capacity) "control: the platform pool keeps max − acceptors − selectors = 6 threads for handlers")
      (is (until 5000 #(= capacity @entered)) (str "control: " capacity " requests entered, entered=" @entered))
      (Thread/sleep 200)
      (is (= capacity @entered) "control: and no more — the rest wait for a thread, which is the freeze")
      (is (.isLowOnThreads ^QueuedThreadPool pool) "control: the pool says so")
      (let [probe (future (let [r (fresh-get port)] (swap! trace conj :probe-answered) r))]
        (is (= ::pending (deref probe 1000 ::pending))
            "control: on platform threads the same probe is NOT answered while the threads are held — the harness can tell")
        (swap! trace conj :released)
        (deliver release true)
        (is (= [200 "fast"] (deref probe 10000 ::timeout)) "control: it is answered once they are released")
        (is (= [:released :probe-answered] @trace) "control: only then"))
      (is (every? #(= [200 "done"] %) (map #(deref % 10000 ::timeout) parked)) "control: and every parked request finished")
      (is (= 32 @entered))
      (finally (deliver release true) (server/stop handle)))))

(deftest virtual-threads-outside-true-false-and-true-beside-a-host-pool-are-refused-naming-the-key-before-jetty-is-reached
  ;; A JVM without virtual threads is refused too; VirtualThreads/areSupported is static
  ;; and no test here can make this JVM lack them, so that branch is read, not run.
  (let [calls (atom 0)]
    (with-redefs [jetty/run-jetty (fn [& _] (swap! calls inc) (throw (IllegalStateException. "never reached")))]
      (doseq [bad ["true" 1 :true]]
        (is (= {:config-key [:virtual-threads?] :value bad}
               (try (server/start app {:port 0 :virtual-threads? bad}) ::started (catch ExceptionInfo e (ex-data e))))
            (str (pr-str bad) " is refused naming [:virtual-threads?]")))
      (let [e (try (server/start app {:port 0 :virtual-threads? true :thread-pool (QueuedThreadPool. 4)}) nil
                   (catch ExceptionInfo e e))]
        (is (= {:config-key [:virtual-threads?]} (ex-data e)) "true beside a host pool is refused, the pool kept out of the data")
        (is (re-find #":thread-pool" (str (ex-message e))) "saying why")))
    (is (= 0 @calls) "refused before Jetty was reached"))
  (let [handle (server/start app {:port 0 :virtual-threads? nil})]
    (try (is (instance? Server (:server handle)) "nil is the absent option") (finally (server/stop handle)))))

(deftest ring-jetty-adapters-pool-options-reach-the-virtual-pool
  (let [read-pool (fn [^QueuedThreadPool p]
                    ;; getQueue is protected: read through reflection, in the test only.
                    (let [q ^org.eclipse.jetty.util.BlockingArrayQueue
                          (.invoke (doto (.getDeclaredMethod QueuedThreadPool "getQueue" (make-array Class 0)) (.setAccessible true))
                                   p (object-array 0))]
                      [(.getMaxThreads p) (.getMinThreads p) (.getIdleTimeout p) (.isDaemon p)
                       (some? (.getVirtualThreadsExecutor p)) (.getCapacity q) (.getMaxCapacity q)]))]
    (with-server {:max-threads 12 :min-threads 9 :thread-idle-timeout 1234 :daemon? true :max-queued-requests 77}
      (fn [_ pool] (is (= [12 9 1234 true true 9 77] (read-pool pool))
                       "[max min idle daemon virtual queue-capacity queue-max] are the host's options")))
    (with-server {}
      (fn [_ pool] (is (= [50 8 60000 false true 8 Integer/MAX_VALUE] (read-pool pool))
                       "and ring-jetty-adapter's defaults without them")))))

;; --- defaults for connections and bodies that come slowly -------------------------------

(defn- read-config [handle]
  (let [conn ^ServerConnector (first (.getConnectors ^Server (:server handle)))
        cfg  (.getHttpConfiguration ^org.eclipse.jetty.server.HttpConnectionFactory
                                    (.getConnectionFactory conn org.eclipse.jetty.server.HttpConnectionFactory))]
    [(.getIdleTimeout conn) (.getMinRequestDataRate cfg) (.getSendServerVersion cfg)]))

(deftest the-connector-idles-at-30-s-the-body-rate-floor-is-500-and-no-response-names-the-server--host-options-override
  (let [seen (atom nil)]
    (doseq [[opts expected label] [[{} [30000 500 false] "the base's defaults"]
                                   [{:max-idle-time 1234 :send-server-version? true} [1234 500 true] "the host's options win"]
                                   [{:max-idle-time nil} [30000 500 false] "an explicit nil is the default"]
                                   [{:configurator (fn [s] (let [cfg (.getHttpConfiguration ^org.eclipse.jetty.server.HttpConnectionFactory
                                                                                            (.getConnectionFactory ^ServerConnector (first (.getConnectors ^Server s))
                                                                                                                   org.eclipse.jetty.server.HttpConnectionFactory))]
                                                             (reset! seen (.getMinRequestDataRate cfg))
                                                             (.setMinRequestDataRate cfg 0)))}
                                    [30000 0 false] "a host configurator runs after the base's and can lower the rate"]]]
      (let [handle (server/start app (assoc opts :port 0))]
        (try (is (= expected (read-config handle)) label)
             (finally (server/stop handle)))))
    (is (= 500 @seen) "and it saw the base's 500 before changing it"))
  (doseq [[opts server-header] [[{} nil] [{:send-server-version? true} ["Jetty(12.1.8)"]]]]
    (let [handle (server/start app (assoc opts :port 0))]
      (try (is (= server-header (get-in (http (:port handle) "GET" "/me") [:headers "server"]))
               (str "Server header with " (pr-str opts) " (the control names Jetty's version: a bump changes it)"))
           (finally (server/stop handle))))))

(defn- capture-root
  "Runs `f` with a logback appender on the ROOT logger, which sees every thread — Jetty's
  included, which tools.logging's test factory cannot — and answers what it captured as
  `[logger level has-throwable? message]`."
  [f]
  (let [context  ^ch.qos.logback.classic.LoggerContext (org.slf4j.LoggerFactory/getILoggerFactory)
        root     (.getLogger context "ROOT")
        captured (atom [])
        appender (doto (proxy [ch.qos.logback.core.AppenderBase] []
                         (append [^ch.qos.logback.classic.spi.ILoggingEvent event]
                           (swap! captured conj [(.getLoggerName event) (str (.getLevel event))
                                                 (some? (.getThrowableProxy event)) (.getFormattedMessage event)])))
                   (.setContext context)
                   (.start))]
    (.addAppender root appender)
    (try (f captured) (finally (.detachAppender root appender)))))

(defn- slurp-app [rid seen]
  (wb/handler {:routes [] :session {:key KEY} :csrf false
               :sessionless {"/slurp" (fn [r] (reset! rid (:wb/request-id r))
                                        (let [body (slurp (:body r))] (reset! seen (count body)) {:status 200 :body "ok"}))}}))

(defn- raw-post
  "Writes a POST of `n` declared bytes to /slurp by hand, sending `chunks` of it with
  `pause-ms` between them, then reads the status line. `[status-line writer-outcome]`."
  [port n chunks pause-ms]
  (with-open [socket (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 8000))]
    (let [out    (.getOutputStream socket)
          reader (future (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream socket)))))
          write  (fn [^String s] (.write out (.getBytes s "US-ASCII")) (.flush out))]
      (write (str "POST /slurp HTTP/1.1\r\nHost: localhost\r\nContent-Length: " n "\r\n\r\n"))
      (let [outcome (try (doseq [c chunks] (write c) (when (pos? pause-ms) (Thread/sleep (long pause-ms))))
                         :all-sent
                         (catch java.io.IOException _ :cut))]
        [(deref reader 8000 ::no-status) outcome]))))

(defn- settled [captured pred]
  (let [end (+ (System/currentTimeMillis) 10000)]
    (loop [] (cond (pred @captured) @captured
                   (> (System/currentTimeMillis) end) @captured
                   :else (do (Thread/sleep 20) (recur))))))

(deftest a-body-trickling-below-500-bytes-a-second-is-cut-with-a-408-and-one-info-line--a-whole-body-passes
  ;; 300 bytes in 10-byte chunks every 100 ms is 100 B/s. Jetty checks the rate on every
  ;; read from the first byte; after the second chunk 20 bytes have arrived where 50 were
  ;; due, so the read that follows it fails (measured at 107 ms). Scheduling delay only
  ;; brings that forward. The 8 s and 10 s waits are hang guards, not the criterion.
  (let [trickle (repeat 30 "xxxxxxxxxx")
        norm    (fn [events] (mapv (fn [[l lvl t m]] [l lvl t (clojure.string/replace m #"\d+ms$" "<n>ms")]) events))
        access? (fn [events] (some #(= "dev.arkaitz.web-base.log" (first %)) events))
        run     (fn [opts chunks pause]
                  (let [rid (atom nil) seen (atom nil)
                        handle (server/start (slurp-app rid seen) (assoc opts :port 0))]
                    (try (capture-root (fn [captured]
                                         (let [[status outcome] (raw-post (:port handle) 300 chunks pause)]
                                           {:status status :outcome outcome :rid @rid :seen @seen
                                            :events (norm (settled captured access?))})))
                         (finally (server/stop handle)))))]
    (let [{:keys [status outcome rid seen events]} (run {} trickle 100)]
      (is (= "HTTP/1.1 408 Request Timeout" status) "the trickle is answered 408")
      (is (= :cut outcome) "and cut before the client finished sending it")
      (is (nil? seen) "the handler never had the body")
      (is (= [["dev.arkaitz.web-base.error" "INFO" false
               (str "request body not received: org.eclipse.jetty.http.BadMessageException → 408 {:request-id " rid ", :uri /slurp}")]
              ["dev.arkaitz.web-base.log" "INFO" false "POST /slurp 408 <n>ms"]]
             events)
          "logged as one INFO line and the access line: no ERROR, no stack, nothing from Jetty"))
    (let [{:keys [status seen events]} (run {} [(apply str trickle)] 0)]
      (is (= ["HTTP/1.1 200 OK" 300] [status seen]) "control: the same body at once is served whole")
      (is (= [["dev.arkaitz.web-base.log" "INFO" false "POST /slurp 200 <n>ms"]] events) "with only its access line"))
    (let [{:keys [status seen]} (run {:configurator (fn [s] (doseq [c (.getConnectors ^Server s)]
                                                             (.setMinRequestDataRate
                                                              (.getHttpConfiguration ^org.eclipse.jetty.server.HttpConnectionFactory
                                                                                     (.getConnectionFactory ^ServerConnector c org.eclipse.jetty.server.HttpConnectionFactory))
                                                              0)))}
                                     trickle 100)]
      (is (= ["HTTP/1.1 200 OK" 300] [status seen])
          "control: with the rate floor off the same trickle is served, so the 408 above is the floor's"))))

(deftest through-a-real-jetty-a-client-that-hangs-up-mid-body-is-one-info-line-no-error-no-stack
  (let [rid (atom nil) seen (atom nil)
        handle (server/start (slurp-app rid seen) {:port 0})]
    (try
      (capture-root
       (fn [captured]
         (with-open [socket (java.net.Socket. "127.0.0.1" (int (:port handle)))]
           (let [out (.getOutputStream socket)]
             (.write out (.getBytes "POST /slurp HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n0123456789" "US-ASCII"))
             (.flush out)
             (Thread/sleep 200)))
         (let [events (settled captured #(some (fn [e] (= "dev.arkaitz.web-base.log" (first e))) %))]
           (is (= [["dev.arkaitz.web-base.error" "INFO" false
                    (str "request body not received: org.eclipse.jetty.server.internal.HttpConnection$HttpEofException → 400 {:request-id "
                         @rid ", :uri /slurp}")]
                   ["dev.arkaitz.web-base.log" "INFO" false "POST /slurp 400 <n>ms"]]
                  (mapv (fn [[l lvl t m]] [l lvl t (clojure.string/replace m #"\d+ms$" "<n>ms")]) events))
               "one INFO line naming Jetty's own class, then the access line; no ERROR, no stack, nothing from Jetty"))))
      (finally (server/stop handle)))))

(defn- half-closed-exchange
  "Writes `head` and `body` by hand, half-closes the output — the client ending its stream
  where it stopped — and reads the whole answer: `[status-line request-id body]`."
  [port ^String head ^String body]
  (with-open [socket (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 8000))]
    (let [out (.getOutputStream socket)]
      (.write out (.getBytes (str head body) "ISO-8859-1"))
      (.flush out)
      (.shutdownOutput socket)
      (let [answer (slurp (.getInputStream socket) :encoding "ISO-8859-1")
            [head* body*] (str/split answer #"\r\n\r\n" 2)]
        [(first (str/split-lines head*))
         (second (re-find #"(?im)^X-Request-Id: (\S+)$" head*))
         body*]))))

(deftest through-a-real-jetty-a-declared-multipart-upload-the-client-breaks-off-inside-a-file-part-is-its-400--one-info-line--the-route-never-runs--and-its-temporary-file-is-deleted
  ;; DELIBERATE: the request's own `created` atom is captured by redefining the private
  ;; `request-store` — JVM-global, which this sequential suite allows — because a diff of
  ;; java.io.tmpdir is shared with every other process and could not show a file was made.
  (let [ran    (atom [])
        box    (atom nil)
        store  @#'wb/request-store
        app    (wb/handler {:routes  [["/m" {:wb/multipart {:max-file-size 1000}
                                             :post (fn [_] (swap! ran conj :m) {:status 200 :body "ok"})}]]
                            :session {:key KEY} :csrf false})
        part   "--B\r\nContent-Disposition: form-data; name=\"f\"; filename=\"a.txt\"\r\nContent-Type: text/plain\r\n\r\nhello"
        whole  (str part "\r\n--B--\r\n")
        head   (fn [n] (str "POST /m HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary=B\r\n"
                            "Content-Length: " n "\r\nAccept: text/plain\r\nConnection: close\r\n\r\n"))
        norm   (fn [events] (mapv (fn [[l lvl t m]] [l lvl t (str/replace m #"\d+ms$" "<n>ms")]) events))
        access (fn [events] (some #(= "dev.arkaitz.web-base.log" (first %)) events))]
    (with-redefs [wb/request-store (fn [created n] (reset! box created) (store created n))]
      (let [handle (server/start app {:port 0})]
        (try
          ;; Witness: the same route and part, whole, is parsed into one temporary file and
          ;; served — so the cut below reaches a file part and its 400 is the cut's.
          (capture-root
           (fn [captured]
             (let [[status _ body] (half-closed-exchange (:port handle) (head (count whole)) whole)
                   events (settled captured access)]
               (is (= ["HTTP/1.1 200 OK" "ok" [:m] 1 [["dev.arkaitz.web-base.log" "INFO" false "POST /m 200 <n>ms"]]]
                      [status body @ran (count @@box) (norm events)])
                   "witness: the whole body reaches the route through one temporary file, only the access line logged"))))
          (reset! ran []) (reset! box nil)
          (capture-root
           (fn [captured]
             (let [[status rid body] (half-closed-exchange (:port handle) (head 500) part)
                   events (settled captured access)
                   files  @@box]
               (is (= 1 (count files))
                   (str "witness: the cut came after the parser opened the part's temporary file and the store noted it."
                        " With none, either the cut fell before the file part (and 'deleted' below proves nothing) or the"
                        " store made a file it did not note in `created`, which nothing deletes — a leak"))
               (is (some->> rid (re-matches id-pattern))
                   "witness: the answer carries the base's request id — so the 400 is the base's, not one Jetty wrote itself")
               (is (= ["HTTP/1.1 400 Bad Request" "400" []
                       [["dev.arkaitz.web-base.error" "INFO" false
                         (str "request body not received: org.eclipse.jetty.server.internal.HttpConnection$HttpEofException → 400 {:request-id "
                              rid ", :uri /m}")]
                        ["dev.arkaitz.web-base.log" "INFO" false "POST /m 400 <n>ms"]]
                       [false]]
                      [status body @ran (norm events) (mapv #(.exists ^java.io.File %) files)])
                   (str "the client's 400, one INFO line naming Jetty's class, the access line, no route, the file gone."
                        " A 500 with an ERROR event means `lost!` no longer marks Jetty's EOF as the client's; a 413 means"
                        " the body's failure was folded into the parser's refusal; [true] means the file outlived its request")))))
          (finally (server/stop handle)))))))

(deftest draining-sets-the-500-byte-floor-on-every-connectors-http-factory-not-only-the-first
  ;; The base's configurator runs before a host's, so a connector a host adds is never
  ;; its to see; the connectors ring-jetty-adapter builds — HTTP and, with :ssl-port,
  ;; HTTPS — are, and this is the loop over them.
  (let [server (Server.)
        c1     (ServerConnector. server)
        c2     (ServerConnector. server)
        proxy  (ServerConnector. server ^"[Lorg.eclipse.jetty.server.ConnectionFactory;"
                                 (into-array org.eclipse.jetty.server.ConnectionFactory
                                             [(org.eclipse.jetty.server.ProxyConnectionFactory.)]))
        rate   (fn [^ServerConnector c]
                 (.getMinRequestDataRate (.getHttpConfiguration ^org.eclipse.jetty.server.HttpConnectionFactory
                                                                (.getConnectionFactory c org.eclipse.jetty.server.HttpConnectionFactory))))
        seen   (atom [])]
    (doseq [c [c1 c2 proxy]] (.addConnector server c))
    (.setHandler server (org.eclipse.jetty.server.handler.DefaultHandler.))
    (is (= [0 0] (mapv rate [c1 c2])) "witness: Jetty's own default is no floor, on each")
    (is (not (identical? (.getConnectionFactory c1 org.eclipse.jetty.server.HttpConnectionFactory)
                         (.getConnectionFactory c2 org.eclipse.jetty.server.HttpConnectionFactory)))
        "witness: each connector has a factory of its own, so setting one cannot set the other")
    ((@#'server/draining 1234 (fn [s] (swap! seen conj (mapv rate [c1 c2])))) server)
    (is (= [500 500] (mapv rate [c1 c2])) "both connectors carry the floor")
    (is (= [[500 500]] @seen) "and the host's configurator, run after, sees both set")
    (is (nil? (.getConnectionFactory proxy org.eclipse.jetty.server.HttpConnectionFactory))
        "a connector with no HTTP factory is passed over, not an error")))

(defn- raw-exchange
  "One request written by hand on a connection of its own, read to its end: the status
  line, the headers by lower-cased name, and the body. Hand-written, so a path reaches
  Jetty exactly as spelt, malformed escapes included. A GET with no body unless `method`
  and `extra` header lines say otherwise."
  [port path & {:keys [method extra] :or {method "GET" extra ""}}]
  (with-open [s (doto (java.net.Socket.) (.connect (java.net.InetSocketAddress. "127.0.0.1" (int port)) 5000)
                      (.setSoTimeout 10000))]
    (let [out (.getOutputStream s)]
      (.write out (.getBytes (str method " " path " HTTP/1.1\r\nHost: localhost\r\nAccept: text/plain\r\nConnection: close\r\n" extra "\r\n")
                             "ISO-8859-1"))
      (.flush out)
      (let [[head body] (str/split (slurp (.getInputStream s) :encoding "UTF-8") #"\r\n\r\n" 2)
            [status-line & lines] (str/split-lines head)]
        {:status-line status-line
         :headers     (into {} (map (fn [l] (let [[k v] (str/split l #":\s*" 2)] [(str/lower-case k) v]))) lines)
         :body        body}))))

(deftest a-path-with-a-malformed-percent-escape-is-a-400-never-a-raw-exception--the-bases-own-where-jetty-lets-it-through
  ;; reitit's url-decode throws on an escape not followed by two hex digits. Jetty 12.1.8
  ;; refuses one in a path segment with a 400 of its own, but forwards one after a `;`
  ;; under every URI compliance (measured 2026-12-08), and until 0.31.1 those threw at
  ;; the adapter: Jetty's raw 500, naming the exception. The base now answers them
  ;; itself, inside the request id and the security headers. The rows Jetty refuses are
  ;; also asked of the handler directly, the only way to see the guard covers them: which
  ;; layer answers them through Jetty is Jetty's business, so it is not asserted.
  (let [seen   (atom [])
        record (fn [{:keys [uri]}] (swap! seen conj uri) {:status 200 :body "ok"})
        ;; A parameter and a catch-all too: the match decodes their segments itself, in
        ;; the request id's layer, before any guard (Phase-3 panel, 2026-12-11).
        app    (wb/handler {:routes  [["/me" {:get record}] ["/users/:id" {:get record}] ["/files/*rest" {:get record}]]
                            :session {:key KEY :cookie-attrs {:secure false}}
                            :csrf    false})
        taken  (fn [] (let [v @seen] (reset! seen []) v))
        handle (server/start app {:port 0})
        wire   (fn [path & options]
                 (let [{:keys [status-line headers body]} (apply raw-exchange (:port handle) path options)]
                   [status-line (boolean (re-matches id-pattern (get headers "x-request-id" ""))) (get headers "x-frame-options")
                    body (taken)]))]
    (try
      (is (= ["HTTP/1.1 200 OK" true "DENY" "ok" ["/me"]] (wire "/me"))
          "witness: a good path reaches the route, which records it, and the base's headers are read off the wire")
      (is (= ["HTTP/1.1 404 Not Found" true "DENY" "404" []] (wire "/me;x=1"))
          "witness: Jetty forwards a path with a `;` to the base, and a `;` alone is not what is refused")
      (is (= ["HTTP/1.1 200 OK" true "DENY" "ok" ["/users/a%20b"]] (wire "/users/a%20b"))
          "witness: a well-formed escape reaches its route — an escape alone is not what is refused")
      (doseq [path ["/me;x=%zz" "/me;%zz" "/nope;%zz" "/me;x=%" "/me;x=%4" "/wb/htmx.js;%zz"
                    "/users/1;%zz" "/users/1;x=%zz" "/files/a;%zz"]]
        (is (= ["HTTP/1.1 400 Bad Request" true "DENY" "400" []] (wire path))
            (str path ": the base's own 400, with its request id and headers, and no route ran"
                 " — a 500 is the raw exception at the adapter; a 400 without the id is Jetty's,"
                 " so this row no longer reaches the base")))
      ;; A multipart content type makes the body limit ask the router for the route's
      ;; spec, which decodes a parameter before anything inner runs (Phase-3 panel).
      (doseq [method ["GET" "POST"] path ["/users/1;%zz" "/files/a;%zz"]]
        (is (= ["HTTP/1.1 400 Bad Request" true "DENY" "400" []]
               (wire path :method method :extra "Content-Type: multipart/form-data; boundary=X\r\nContent-Length: 0\r\n"))
            (str method " " path " as multipart: the base's own 400 — a 500 is the body limit's route lookup throwing")))
      (doseq [path ["/me%zz" "/files/a%" "/%E0%A4%A" "/users/%zz" "/files/%zz"]]
        (is (= ["HTTP/1.1 400 Bad Request" []] ((juxt first last) (wire path)))
            (str path ": through Jetty, a 400 and no route ran"))
        (is (= [400 "400" []]
               (let [r (app {:request-method :get :uri path :scheme :http :server-name "localhost" :server-port 80
                             :remote-addr "127.0.0.1" :headers {"host" "localhost" "accept" "text/plain"}})]
                 [(:status r) (:body r) (taken)]))
            (str path ": called directly, the base's 400 too — the guard covers the whole class, not only what Jetty forwards")))
      (finally (server/stop handle)))))

(deftest through-a-real-jetty-a-malformed-escape-in-the-query-or-an-urlencoded-body-reaches-the-base-and-is-its-400--no-route-runs
  ;; Jetty 12 refuses a malformed escape in a path segment itself, but not in the query
  ;; or a body (measured 2026-12-19): those reach Ring, whose parser dropped the pair in
  ;; silence until 0.32.4. The request id tells the base's 400 from one Jetty wrote.
  (let [seen   (atom [])
        echo   (fn [r] (swap! seen conj (:params r)) {:status 200 :body (pr-str (into (sorted-map) (:params r)))})
        app    (wb/handler {:routes [["/f" {:get echo :post echo}]] :session {:key KEY :cookie-attrs {:secure false}} :csrf false})
        taken  (fn [] (let [v @seen] (reset! seen []) v))
        handle (server/start app {:port 0})
        wire   (fn [path & options]
                 (let [{:keys [status-line headers body]} (apply raw-exchange (:port handle) path options)]
                   [status-line (boolean (re-matches id-pattern (get headers "x-request-id" ""))) body (taken)]))
        form   (fn [body] (str "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: " (count body) "\r\n\r\n" body))]
    (try
      (is (= ["HTTP/1.1 200 OK" true "{\"a\" \"A\", \"b\" \"x\"}" [{"a" "A" "b" "x"}]] (wire "/f?a=%41&b=x"))
          "witness: a query with whole escapes reaches the route with every pair, through Jetty")
      (is (= ["HTTP/1.1 200 OK" true "{\"a\" \"A\", \"b\" \"x\"}" [{"a" "A" "b" "x"}]]
             (wire "/f" :method "POST" :extra (form "a=%41&b=x")))
          "witness: the same as a form body, through Jetty")
      (is (= ["HTTP/1.1 400 Bad Request" true "400" []] (wire "/f?a=%zz&b=x"))
          "a malformed escape in the query: the base's 400 with its request id, no route run — a 200 with {\"b\" \"x\"} is Ring's silent drop; a 400 without the id is Jetty's, so the row no longer reaches the base")
      (is (= ["HTTP/1.1 400 Bad Request" true "400" []] (wire "/f" :method "POST" :extra (form "a=%zz&b=x")))
          "a malformed escape in a form body: the base's 400, no route run — a 200 with {\"b\" \"x\"} is Ring's silent drop")
      (finally (server/stop handle)))))

(deftest through-a-real-jetty-a-nul-in-a-path-parameter-the-query-or-a-form-is-the-bases-400--no-route-runs
  ;; Jetty 12.1.8 refuses %00 in a path segment itself, but forwards one after a `;`, which
  ;; reached the route as a parameter with a NUL in it (measured 2026-12-26).
  (let [seen   (atom [])
        record (fn [r] (swap! seen conj [(:path-params r) (:params r)]) {:status 200 :body "ok"})
        app    (wb/handler {:routes  [["/users/:id" {:get record :post record}]]
                            :session {:key KEY :cookie-attrs {:secure false}} :csrf false})
        taken  (fn [] (let [v @seen] (reset! seen []) v))
        handle (server/start app {:port 0})
        wire   (fn [path & options]
                 (let [{:keys [status-line headers body]} (apply raw-exchange (:port handle) path options)]
                   [status-line (boolean (re-matches id-pattern (get headers "x-request-id" ""))) body (taken)]))
        form   (fn [body] [:method "POST" :extra (str "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: " (count body) "\r\n\r\n" body)])]
    (try
      (is (= ["HTTP/1.1 200 OK" true "ok" [[{:id "1;x=\u0001"} {"a" "\u0001"}]]] (wire "/users/1;x=%01?a=%01"))
          "witness: the character after NUL reaches the route through Jetty, in the path and in the query")
      (is (= ["HTTP/1.1 200 OK" true "ok" [[{:id "1"} {"a" "\u0001"}]]] (apply wire "/users/1" (form "a=%01"))) "witness: and in a form")
      (doseq [[path options] [["/users/1;x=%00" nil] ["/users/1;%00" nil] ["/users/1?a=%00" nil] ["/users/1" (form "a=%00")]]]
        (is (= ["HTTP/1.1 400 Bad Request" true "400" []] (apply wire path options))
            (str path " " (last options) ": the base's 400 with its request id, no route run — a 400 without the id is"
                 " Jetty's, so this row no longer reaches the base")))
      (finally (server/stop handle)))))

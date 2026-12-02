(ns dev.arkaitz.web-base.precompressed-test
  "An asset with a precompressed sibling — `F.br`, `F.gz`, written by a build — is answered
  with the coding the request's `Accept-Encoding` takes best, under every root the base
  serves: an `:assets` root, a plugin's, the host's `:static`. Every answer for such a file
  varies on `Accept-Encoding`; a file without siblings is answered as before."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dev.arkaitz.web-base :as wb]
            [ring.middleware.session.memory :as memory]
            [ring.mock.request :as mock])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.util Arrays]
           [java.util.zip GZIPInputStream]))

(def ^:private app
  (wb/handler {:routes  [["/me" {:get (fn [_] {:status 200 :body "me"})}]]
               :session {:store (memory/memory-store)}
               :csrf    false
               :assets  [{:path "/h/" :root "public"}]
               :plugins [{:wb.plugin/name :p :assets {:path "/p/" :root "public"}}]
               :static  {:root "public"}}))

(def ^:private roots
  "The fixtures, under `test/resources/public/cz/`, through each kind of root."
  ["/h/cz/" "/p/cz/" "/cz/"])

(defn- bytes-of [x]
  (cond (nil? x) nil
        (bytes? x) x
        (string? x) (.getBytes ^String x "UTF-8")
        :else (with-open [in (io/input-stream x) out (ByteArrayOutputStream.)]
                (io/copy in out) (.toByteArray out))))

(defn- fixture [name] (bytes-of (io/resource (str "public/cz/" name))))

(defn- gunzip [^bytes b]
  (with-open [in (GZIPInputStream. (io/input-stream b)) out (ByteArrayOutputStream.)]
    (io/copy ^InputStream in out) (.toByteArray out)))

(defn- request [method path accept]
  (cond-> (mock/request method path) accept (mock/header "Accept-Encoding" accept)))

(defn- seen
  "The answer as the assertions read it: status, the headers that negotiate, and the body."
  [r]
  (let [h (:headers r)]
    {:status (:status r) :encoding (get h "Content-Encoding") :vary (get h "Vary")
     :type (get h "Content-Type") :length (get h "Content-Length") :body (bytes-of (:body r))}))

(defn- same-bytes? [a b] (and a b (Arrays/equals ^bytes a ^bytes b)))

(deftest the-fixtures-are-three-different-byte-strings-and-the-gzip-one-decodes-to-the-file
  ;; Every "which variant was served" assertion below reads bytes and lengths: equal ones would
  ;; make it blind. The .br is not decoded here — the JDK has no brotli decoder — so it is held
  ;; only to differ; the build that writes it proves its round trip.
  (let [x (fixture "x.css") br (fixture "x.css.br") gz (fixture "x.css.gz")]
    (is (every? some? [x br gz]) "witness: the three fixtures are on the classpath")
    (is (= 3 (count (set (map count [x br gz])))) "three different lengths")
    (is (same-bytes? x (gunzip gz)) "the .gz decodes to the file")
    (is (same-bytes? (fixture "gz-only.css") (gunzip (fixture "gz-only.css.gz"))) "and gz-only's .gz to its file")
    (is (nil? (io/resource "public/cz/only.css.br")) "witness: only.css has no sibling")))

(deftest accept-encoding-picks-the-coding-the-request-takes-best
  (let [x (fixture "x.css") variant {nil x "br" (fixture "x.css.br") "gzip" (fixture "x.css.gz")}]
    (doseq [root roots
            :let [identity* (seen (app (request :get (str root "x.css") nil)))]]
      (is (= [200 "text/css"] [(:status identity* ) (:type identity*)]) (str "witness: " root "x.css answers as CSS"))
      (doseq [[accept want] [[nil nil] ["identity" nil] ["deflate" nil] ["gzip" "gzip"] ["gzip, br" "br"]
                             ["br;q=0, gzip" "gzip"] ["br;q=0.5, gzip;q=0.8" "gzip"] ["gzip;q=0, br;q=0" nil]
                             ["*" "br"] ["gzip;q=0, *" "br"] ["br;q=0, *" "gzip"] ["BR" "br"] ["GZip" "gzip"]
                             ["br;q=abc, gzip" "gzip"] ["br;q=2" nil]]
              :let [s (seen (app (request :get (str root "x.css") accept)))
                    b (variant want)]]
        (is (= [200 want "Accept-Encoding" "text/css" (str (count b))]
               [(:status s) (:encoding s) (:vary s) (:type s) (:length s)])
            (str root " Accept-Encoding " (pr-str accept) ": status, coding, Vary, the original's type, the variant's length"))
        (is (same-bytes? b (:body s)) (str root " Accept-Encoding " (pr-str accept) ": the " (or want "identity") " bytes"))))))

(deftest a-file-with-no-sibling-is-answered-as-before
  (doseq [root roots accept ["br, gzip" "*"]
          :let [r (app (request :get (str root "only.css") accept))]]
    (is (= 200 (:status r)) (str "witness: " root "only.css answers"))
    (is (= [nil nil "text/css"] (map #(get-in r [:headers %]) ["Vary" "Content-Encoding" "Content-Type"]))
        (str root "only.css with " accept ": no Vary and no Content-Encoding, its own type"))
    (is (same-bytes? (fixture "only.css") (bytes-of (:body r))) (str root "only.css: its own bytes"))))

(deftest a-file-with-only-a-gz-is-never-served-br
  (doseq [root roots
          [accept want] [["br, gzip" "gzip"] ["br" nil] ["*" "gzip"]]
          :let [s (seen (app (request :get (str root "gz-only.css") accept)))]]
    (is (= [200 want "Accept-Encoding"] [(:status s) (:encoding s) (:vary s)])
        (str root "gz-only.css with " accept))
    (is (same-bytes? (fixture (if want "gz-only.css.gz" "gz-only.css")) (:body s))
        (str root "gz-only.css with " accept ": the bytes of " (or want "the file")))))

(deftest a-304-and-a-head-keep-the-negotiation
  (doseq [root roots accept ["br" nil]
          :let [path (str root "x.css")
                first* (app (request :get path accept))
                date (get-in first* [:headers "Last-Modified"])
                again (app (mock/header (request :get path accept) "If-Modified-Since" date))
                head (seen (app (request :head path accept)))]]
    (is (and (= 200 (:status first*)) (some? date)) (str "witness: " path " answers 200 with a date"))
    (is (= [304 "Accept-Encoding" (when accept "br")] [(:status again) (get-in again [:headers "Vary"]) (get-in again [:headers "Content-Encoding"])])
        (str path " with " (pr-str accept) " revalidated: a 304 that still varies, for the representation it revalidates"))
    (is (= [200 (when accept "br") "Accept-Encoding" (str (count (fixture (if accept "x.css.br" "x.css"))))]
           [(:status head) (:encoding head) (:vary head) (:length head)])
        (str "HEAD " path " with " (pr-str accept) ": negotiated as a GET"))))

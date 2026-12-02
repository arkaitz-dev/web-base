(ns dev.arkaitz.web-base.assets
  "Fingerprinted assets (since 0.30.0). A build writes each asset a second time under a name
  that carries its bytes' fingerprint — `kit.css` as `kit.<16 hex>.css` — and a manifest
  from the path the host knows to the path that is served: `{\"/ui/kit.css\"
  \"/ui/kit.3f9a….css\"}`. The host reads that manifest and hands it to `wb/handler` as
  `:asset-manifest`; the base never looks for a file. A fingerprinted path names its bytes,
  so it is served `immutable` and the shell links it in place of the logical one."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dev.arkaitz.web-base.render :as render])
  (:import [java.io ByteArrayOutputStream IOException InputStream]
           [java.security MessageDigest]
           [java.util Arrays HexFormat]
           [java.util.zip GZIPInputStream]))

(def fingerprint-length
  "Hex digits of SHA-256 a fingerprint keeps: 64 bits, so two versions of one file never
  share a name by chance."
  16)

(defn fingerprint
  "The fingerprint of `bytes`: the first `fingerprint-length` lowercase hex digits of their
  SHA-256."
  [^bytes bytes]
  (subs (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes)) 0 fingerprint-length))

(def ^:private fingerprinted-shape
  "A path whose last segment carries a fingerprint just before its last extension."
  #"^(.*/[^/]*)\.([0-9a-f]{16})(\.[^./]+)$")

(defn logical-path
  "`path` without its fingerprint — `/ui/kit.3f9a….css` → `/ui/kit.css` — or nil when its
  last segment carries none."
  [path]
  (when-let [[_ stem _ ext] (re-matches fingerprinted-shape (str path))]
    (str stem ext)))

(defn fingerprinted-path
  "`path` with fingerprint `fp` before its last extension — `/ui/kit.css` →
  `/ui/kit.<fp>.css` — the inverse of `logical-path`; nil for a last segment with no
  extension, which has nowhere to carry one."
  [path fp]
  (when-let [[_ stem ext] (re-matches #"^(.*/?[^/]*?)(\.[^./]+)$" (str path))]
    (str stem "." fp ext)))

(def base-root
  "Where the base serves its own files from: `/wb/`, out of its jar."
  {:path "/wb/" :root "dev/arkaitz/web_base/public"})

(defn- fingerprint-of [path]
  (nth (re-matches fingerprinted-shape path) 2))

(defn- refuse [k message]
  (throw (ex-info (str "web-base: :asset-manifest " (pr-str k) " " message) {:config-key [:asset-manifest k]})))

(defn- read-bytes
  "The bytes of resource `url`, or the refusal of entry `k` when it cannot be read."
  [k url ^String what]
  (try (with-open [in (io/input-stream url) out (ByteArrayOutputStream.)]
         (io/copy in out)
         (.toByteArray out))
       (catch IOException e
         (refuse k (str what " cannot be read: " (.getMessage e))))))

(defn- gunzipped
  "The bytes the gzip resource `url` decodes to, or the refusal of entry `k` when it does
  not decode."
  [k url]
  ;; The raw stream bound first: a header the gzip stream refuses must not leak it.
  (try (with-open [raw (io/input-stream url) in (GZIPInputStream. raw) out (ByteArrayOutputStream.)]
         (io/copy ^InputStream in out)
         (.toByteArray out))
       (catch IOException e
         (refuse k (str "has a .gz that does not decode: " (.getMessage e))))))

(defn check-manifest!
  "Refuses `manifest` unless every entry is a path the base serves, mapped to that path
  with the fingerprint of the bytes served there, and the `.gz` beside it, when there is
  one, decodes to those very bytes — so a manifest from another build cannot be served as
  `immutable`. `resource-of` answers a path with the classpath resource the base would
  serve there, or nil. A `.br` the JDK cannot decode: the build that writes it proves its
  round trip."
  [manifest resource-of]
  (when (some? manifest)
    (when-not (map? manifest)
      (throw (ex-info "web-base: :asset-manifest is a map from a served path to its fingerprinted path"
                      {:config-key [:asset-manifest]})))
    ;; In printed order: the fault named is the same on every boot, and keys of mixed types
    ;; reach the refusal rather than a ClassCastException.
    (doseq [[k v] (sort-by (comp pr-str key) manifest)]
      (when-not (and (string? k) (string? v) (render/local-path? k) (render/local-path? v))
        (refuse k (str "→ " (pr-str v) ": both are local paths")))
      (when (some #(str/includes? % "%") [k v])
        (refuse k (str "→ " v ": no percent-encoding — the server decodes a request before it finds the file")))
      (when (logical-path k)
        (refuse k "carries a fingerprint itself: the key is the path the host links"))
      (when-not (= k (logical-path v))
        (refuse k (str "→ " v ": the fingerprinted path is the same path with ." (apply str (repeat fingerprint-length "h"))
                       " before its last extension")))
      (when-not (resource-of k)
        (refuse k "names no file the base serves"))
      (let [url   (or (resource-of v) (refuse k (str "→ " v ": no file the base serves is there")))
            bytes (read-bytes k url v)
            found (fingerprint bytes)]
        (when-not (= found (fingerprint-of v))
          (refuse k (str "→ " v ": the bytes there fingerprint as " found " — a manifest from another build")))
        (when-let [gz (resource-of (str v ".gz"))]
          (when-not (Arrays/equals ^bytes bytes ^bytes (gunzipped k gz))
            (refuse k (str "→ " v ": its .gz decodes to other bytes"))))))))

(ns dev.arkaitz.web-base.assets
  "Bundled assets (since 0.31.0; one fingerprinted file per asset in 0.30.0). A build joins
  every stylesheet a page links into one file and every script into another, each named by
  its bytes — `/wb/base-<8 hex>.css`, `/wb/base-<8 hex>.js` — and writes a manifest naming
  them, the integrity of their bytes and the paths each joins, in order:

    {:css {:path \"/wb/base-3f9a0c1e.css\" :integrity \"sha256-…\" :members [\"/wb/wb.css\" …]}
     :js  {:path \"/wb/base-77d2b4a0.js\"  :integrity \"sha256-…\" :members [\"/wb/htmx.min.js\" …]}}

  The host reads that manifest and hands it to `wb/handler` as `:asset-manifest`; the base
  never looks for a file. A bundle's path names its bytes, so it is served `immutable`, and
  the shell links the two bundles, each with its `integrity`, in place of the files they
  join. The name's eight hex digits are there to be unique, not to be checked: the
  `integrity`, the whole SHA-256, is what a browser checks.

  Since 0.32.0 a manifest may also name single files served under a fingerprint — a file a
  page references by its path rather than links, such as an SVG sprite — under `:files`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dev.arkaitz.web-base.render :as render])
  (:import [java.io ByteArrayOutputStream IOException InputStream]
           [java.security MessageDigest]
           [java.util Arrays Base64 HexFormat]
           [java.util.zip GZIPInputStream]))

(def base-root
  "Where the base serves its own files from: `/wb/`, out of its jar. The bundles are
  served from it too."
  {:path "/wb/" :root "dev/arkaitz/web_base/public"})

(def kinds
  "The two bundles, and the extension each one's name ends in."
  {:css "css" :js "js"})

(def ^:private bundle-shape #"^/wb/base-([0-9a-f]{8})\.(css|js)$")

(defn- sha256 ^bytes [^bytes bytes] (.digest (MessageDigest/getInstance "SHA-256") bytes))

(defn fingerprint
  "The first eight lowercase hex digits of the SHA-256 of `bytes`: what a bundle's name
  carries."
  [^bytes bytes]
  (subs (.formatHex (HexFormat/of) (sha256 bytes)) 0 8))

(defn integrity
  "The Subresource Integrity of `bytes`: `sha256-` and the base64 of their whole SHA-256."
  [^bytes bytes]
  (str "sha256-" (.encodeToString (Base64/getEncoder) (sha256 bytes))))

(defn bundle-path
  "The path the bundle of `kind` (`:css` or `:js`) with fingerprint `fp` is served at."
  [kind fp]
  (str "/wb/base-" fp "." (kinds kind)))

(defn bundle-path?
  "Whether `path` has the shape of a bundle's, whichever build wrote it."
  [path]
  (boolean (re-matches bundle-shape (str path))))

(defn file-path
  "The path single file `logical` (`/ui/icons.svg`) with fingerprint `fp` is served at:
  the same directory, the fingerprint before the extension — `/ui/icons.3f9a0c1e.svg`.
  Nil when `logical` has no extension to put it before."
  [logical fp]
  (when-let [[_ stem ext] (re-matches #"(.*/[^/]+)\.([A-Za-z0-9]+)" (str logical))]
    (str stem "." fp "." ext)))

(defn served-paths
  "Every path `manifest` serves `immutable`: its two bundles' and its single files'."
  [manifest]
  (into (set (keep #(get-in manifest [% :path]) (keys kinds)))
        (map :path (vals (:files manifest)))))

(defn- refuse [k message]
  (let [ks (if (vector? k) k [k])]
    (throw (ex-info (str "web-base: :asset-manifest " (str/join " " (map pr-str ks)) " " message)
                    {:config-key (into [:asset-manifest] ks)}))))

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

(defn- check-bytes!
  "Refuses entry `k` unless the bytes the base serves at `path` — read through
  `resource-of` — fingerprint as `fp` and have integrity `given`, with a `.gz` beside them,
  when there is one, that decodes to those very bytes."
  [k path fp given resource-of]
  (let [url   (or (resource-of path) (refuse k (str "→ " path ": no file the base serves is there")))
        bytes (read-bytes k url path)]
    (when-not (= (fingerprint bytes) fp)
      (refuse k (str "→ " path ": the bytes there fingerprint as " (fingerprint bytes) " — a manifest from another build")))
    (when-not (= given (integrity bytes))
      (refuse k (str "→ " path ": its :integrity is not that of the bytes there")))
    (when-let [gz (resource-of (str path ".gz"))]
      (when-not (Arrays/equals ^bytes bytes ^bytes (gunzipped k gz))
        (refuse k (str "→ " path ": its .gz decodes to other bytes"))))))

(defn check-manifest!
  "Refuses `manifest` unless it names both bundles, each at a path of a bundle's shape for
  its kind, whose bytes — read through `resource-of`, a path to the classpath resource the
  base serves there or nil — carry that path's fingerprint and the `:integrity` it gives,
  with a `.gz` beside it, when there is one, that decodes to those very bytes; and unless
  each bundle joins exactly the paths `linked` (`{:css [...] :js [...]}`, what the shell
  links without a manifest) names, in that order — so a manifest whose bundles are not
  the files beside it, or from a build that left a stylesheet or a script out, refuses to
  start rather than serve a page without it. What it cannot see is a whole build left over
  — manifest and bundles together — whose members have changed since: their bytes are not
  compared, which is why a build starts from a clean class directory. A `.br` the JDK
  cannot decode: the build that writes it proves its round trip.

  `:files` (since 0.32.0), when present, names single files served under a fingerprint —
  `{\"/ui/icons.svg\" {:path \"/ui/icons.3f9a0c1e.svg\" :integrity …}}` — each checked as a
  bundle is: its path the logical one's with the fingerprint of the bytes there."
  [manifest resource-of linked]
  (when (some? manifest)
    (when-not (and (map? manifest) (= (set (keys kinds)) (disj (set (keys manifest)) :files)))
      (throw (ex-info (str "web-base: :asset-manifest is a map of :css and :js, each {:path :integrity :members},"
                           " and maybe :files, {logical {:path :integrity}}")
                      {:config-key [:asset-manifest]})))
    ;; Each entry is checked to be a map before it is destructured: a list would be read
    ;; as key-value pairs and throw rather than be refused.
    (doseq [k [:css :js]
            :let [entry (get manifest k)
                  _ (when-not (and (map? entry) (= #{:path :integrity :members} (set (keys entry))))
                      (refuse k "is a map of :path, :integrity and :members, and nothing else"))
                  {:keys [path members] given :integrity} entry]]
      (when-not (and (string? path) (render/local-path? path) (bundle-path? path) (str/ends-with? path (str "." (kinds k))))
        (refuse k (str ":path " (pr-str path) " is not a bundle's: /wb/base-<8 hex>." (kinds k))))
      (when-not (and (vector? members) (every? string? members))
        (refuse k (str ":members " (pr-str members) " is a vector of the paths the bundle joins")))
      (when-not (= (get linked k) members)
        (refuse k (str "joins " (pr-str members) " where the shell links " (pr-str (get linked k))
                       " — a build that does not match this config")))
      (check-bytes! k path (second (re-matches bundle-shape path)) given resource-of))
    (when-let [[_ files] (find manifest :files)]
      (when-not (and (map? files) (seq files))
        (refuse :files "is a map of each single file's logical path to {:path :integrity}"))
      (doseq [[logical entry] files
              :let [k [:files logical]
                    _ (when-not (and (string? logical) (render/local-path? logical) (file-path logical "0"))
                        (refuse k "is no local path of a file with an extension"))
                    _ (when-not (and (map? entry) (= #{:path :integrity} (set (keys entry))))
                        (refuse k "is a map of :path and :integrity, and nothing else"))
                    {:keys [path] given :integrity} entry]]
        (let [fp (when (string? path) (second (re-matches #".*\.([0-9a-f]{8})\.[A-Za-z0-9]+" path)))]
          (when-not (and fp (= path (file-path logical fp)))
            (refuse k (str ":path " (pr-str path) " is not " logical " named by a fingerprint: "
                           (file-path logical "<8 hex>"))))
          (check-bytes! k path fp given resource-of))))))

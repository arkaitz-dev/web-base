(ns dev.arkaitz.web-base.htmx-test
  "What web-base reads of htmx's own request headers."
  (:require [clojure.test :refer [deftest is]]
            [dev.arkaitz.web-base.htmx :as htmx]))

(defn- from [url] {:headers (cond-> {} url (assoc "hx-current-url" url))})

(deftest current-path-is-the-raw-path-of-the-page-the-request-came-from
  (doseq [[url want why] [["http://localhost:3000/cart" "/cart" "a page's path"]
                          ["https://shop.example/orders/7?all=1#top" "/orders/7" "its query and fragment are no part of it"]
                          ["https://shop.example/a%20b/%C3%B1" "/a%20b/%C3%B1" "percent-encoded as sent, as Ring's :uri is"]
                          ["https://shop.example" nil "no path at all"]
                          ["/cart" "/cart" "a relative URL with an absolute path"]
                          ["cart" nil "a path that is not absolute"]
                          ["http://bad host/x" nil "no URL: nil, never an exception"]
                          ["" nil "an empty header"]
                          [nil nil "no header"]]]
    (is (= want (htmx/current-path (from url))) (str why ": " (pr-str url)))))

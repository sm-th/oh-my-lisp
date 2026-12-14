(ns build
  "Builds site/_site from site/. Each link to a stylesheet or script gets
  ?v=<hash of the file>, so browsers and the GitHub Pages cache, which keeps
  assets for hours, fetch a changed file at once."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:private out "site/_site")

(def ^:private stamped
  "The assets whose links carry a hash."
  ["site.css" "site.js"])

(defn- digest
  "The first 10 hex digits of the SHA-256 of the file at `path`."
  [path]
  (let [bytes (.digest (java.security.MessageDigest/getInstance "SHA-256") (fs/read-all-bytes path))]
    (subs (apply str (map #(format "%02x" %) bytes)) 0 10)))

(defn- stamp
  "`html` with each link to assets/<file> followed by ?v=<hash>."
  [html]
  (reduce (fn [s f]
            (str/replace s (str "assets/" f "\"")
                         (str "assets/" f "?v=" (digest (fs/path "site/assets" f)) "\"")))
          html stamped))

(defn build!
  "Write site/_site afresh."
  []
  (fs/delete-tree out)
  (fs/copy-tree "site/assets" (fs/path out "assets"))
  (fs/copy "site/CNAME" out)
  (doseq [page ["index.html" "404.html"]]
    (spit (str (fs/path out page)) (stamp (slurp (str (fs/path "site" page))))))
  (println "Built" out))

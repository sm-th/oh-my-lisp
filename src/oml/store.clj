(ns oml.store
  "A store of objects: the files under an explicit root, read as data and
  never evaluated.

    <root>/wiki/<kind>/<name>.clj   one literal EDN map with
                                    :id :<kind>/<name> and :kind :<kind>
    <root>/<path>.md                a Markdown note {:id :note/<path, / as ->
                                    :kind :note :path :title :text}, its
                                    exact text kept

  Other files (scripts, dotfiles, .git) are not objects. A symlink is never
  followed. References are qualified keywords among an object's values (not
  map keys, not its own :id) whose namespace is a kind in the store. A
  correction is a new object whose :replaces names what it replaces: one ID
  or a vector of IDs. Nothing is edited or deleted: create! only appends.
  A kind may have a type, an object of kind :type that create! checks new
  objects of that kind against (see oml.types).

  `open` reads every file and returns {:root :objects :problems}. A problem
  (an unreadable file, two files for one ID, a reference to nothing, a
  link not followed) is reported, never skipped silently; the objects it
  does not affect stay usable. The queries work on that value."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [oml.types :as types])
  (:import (java.nio ByteBuffer)
           (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)
           (java.nio.file FileAlreadyExistsException)))

(defn- fail [msg data] (throw (ex-info msg data)))

(def ^:private kind-re #"[a-z0-9]+(?:-[a-z0-9]+)*")
(def ^:private name-re #"[A-Za-z0-9][A-Za-z0-9._-]*")

;; ---------------------------------------------------------------------------
;; Reading files as data

(defn- root-path
  "The real path of store directory `root`, which must be given."
  [root]
  (when (str/blank? (some-> root str))
    (fail "No store root given; there is no default store" {}))
  (when-not (fs/directory? root)
    (fail (str "Store root is not a directory: " root) {:root (str root)}))
  (fs/real-path root))

(defn- walk
  "{:files [[:md|:wiki relative-path]] :problems [..]} for the tree under `dir`."
  [root dir]
  (reduce (fn [acc path]
            (let [file (str (fs/file-name path))
                  rel (str (fs/relativize root path))
                  wiki? (str/starts-with? rel "wiki/")]
              (cond
                (str/starts-with? file ".") acc
                (fs/sym-link? path)
                (cond-> acc
                  (or wiki? (str/ends-with? file ".md") (fs/directory? path))
                  (update :problems conj (str rel ": a symlink, not followed")))
                (fs/directory? path) (merge-with into acc (walk root path))
                (str/ends-with? file ".md") (update acc :files conj [:md rel])
                wiki? (update acc :files conj [:wiki rel])
                :else acc)))
          {:files [] :problems []}
          (sort-by str (fs/list-dir dir))))

(defn- read-text
  "The exact text of UTF-8 file `path`; throws on any invalid byte."
  [path]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))]
    (try (str (.decode decoder (ByteBuffer/wrap (fs/read-all-bytes path))))
         (catch CharacterCodingException _ (fail "not UTF-8 text" {})))))

(defn- markdown [rel text]
  (let [stem (subs rel 0 (- (count rel) 3))]
    {:id (keyword "note" (str/replace stem "/" "-"))
     :kind :note
     :path rel
     :title (or (some-> (re-find #"(?m)^#\h+([^\r\n]+)" text) second str/trim)
                (str (fs/file-name stem)))
     :text text}))

(defn- read-map
  "The one EDN map in `text`. EDN has no evaluation: #= and unknown tags
  are reader errors."
  [text]
  (let [r (java.io.PushbackReader. (java.io.StringReader. text))
        eof (Object.)
        [v more] (try [(edn/read {:eof eof} r) (edn/read {:eof eof} r)]
                      (catch Exception e (fail (str "unreadable EDN: " (ex-message e)) {})))]
    (when-not (and (map? v) (identical? more eof))
      (fail "must hold exactly one map" {}))
    v))

(defn- edn-object [rel text]
  (let [[_ kind nm] (re-matches #"wiki/([^/]+)/([^/]+)\.clj" rel)]
    (when-not (and kind (re-matches kind-re kind) (re-matches name-re nm))
      (fail "not an object file: want wiki/<kind>/<name>.clj" {}))
    (let [v (read-map text)
          id (keyword kind nm)]
      (when-not (= id (:id v)) (fail (str ":id must be " id ", not " (pr-str (:id v))) {}))
      (when-not (= (keyword kind) (:kind v))
        (fail (str ":kind must be " (keyword kind) ", not " (pr-str (:kind v))) {}))
      v)))

(defn- references
  "The IDs object `o` refers to: qualified keywords among its values (not
  map keys, not its own :id) whose namespace is in `kinds`."
  [kinds o]
  (->> (dissoc o :id)
       (tree-seq coll? #(if (map? %) (vals %) %))
       (filter #(and (qualified-keyword? %) (kinds (keyword (namespace %)))))
       distinct))

(defn- replaces
  "The IDs object `o` replaces: its :replaces, one ID or a vector of them."
  [o]
  (let [r (:replaces o)]
    (cond (nil? r) [] (keyword? r) [r] :else r)))

(defn- replaces-problem
  "Why the :replaces of object `o` is invalid among `objects`, or nil."
  [objects o]
  (let [r (:replaces o)]
    (cond (and (some? r) (not (keyword? r)) (not (and (vector? r) (seq r) (every? keyword? r))))
          ":replaces must be an ID or a non-empty vector of IDs"
          (some #{(:id o)} (replaces o)) "cannot replace itself"
          :else (when-let [missing (seq (remove objects (replaces o)))]
                  (str "replaces what does not exist: " (str/join " " missing))))))

(defn- cycles
  "A problem for each replacement cycle among `objects`."
  [objects]
  (let [problems (atom [])]
    (reduce (fn [done id]
              ((fn visit [done path id]
                 (cond (done id) done
                       (path id) (do (swap! problems conj (str id ": replacement cycle")) (conj done id))
                       :else (conj (reduce #(visit %1 (conj path id) %2) done
                                           (filter objects (replaces (objects id))))
                                   id)))
               done #{} id))
            #{} (keys objects))
    @problems))

(defn open
  "Read the store under directory `root`, which must be given and exist:
  {:root real-path :objects (sorted-map id object) :problems [message]}."
  [root]
  (let [root (root-path root)
        {:keys [files problems]} (walk root root)
        results (for [[type rel] files]
                  (try {:path rel
                        :object (let [text (read-text (fs/path root rel))]
                                  (if (= :md type) (markdown rel text) (edn-object rel text)))}
                       (catch clojure.lang.ExceptionInfo e
                         {:problem (str rel ": " (ex-message e))})))
        by-id (group-by (comp :id :object) (filter :object results))
        objects (into (sorted-map) (for [[id [r & more]] by-id :when (not more)] [id (:object r)]))
        kinds (set (map :kind (vals objects)))]
    {:root (str root)
     :objects objects
     :problems (vec (concat
                     problems
                     (keep :problem results)
                     (for [[id rs] by-id :when (next rs)]
                       (str id ": one ID, several files: " (str/join ", " (map :path rs))))
                     (for [o (vals objects) ref (references kinds o) :when (not (objects ref))]
                       (str (:id o) ": refers to " ref ", which does not exist"))
                     (for [o (vals objects) :let [p (replaces-problem objects o)] :when p]
                       (str (:id o) ": " p))
                     (cycles objects)))}))

;; ---------------------------------------------------------------------------
;; Queries

(defn objects
  "Every object of store `st`, sorted by ID."
  [st]
  (vec (vals (:objects st))))

(defn object
  "The object with ID `id` in store `st`, or nil."
  [st id]
  (get-in st [:objects id]))

(defn problems
  "The problems found when store `st` was read."
  [st]
  (:problems st))

(defn backlinks
  "The objects of store `st` that refer to `id`, sorted by ID."
  [st id]
  (let [kinds (set (map :kind (objects st)))]
    (filterv #(some #{id} (references kinds %)) (objects st))))

(defn- replaced-by-index [st]
  (reduce (fn [m o] (reduce #(update %1 %2 (fnil conj (sorted-set)) (:id o)) m (replaces o)))
          {} (objects st)))

(defn replaced-by
  "The IDs of the objects that replace `id`, sorted."
  [st id]
  (vec (get (replaced-by-index st) id)))

(defn current
  "The objects of store `st` that nothing replaces, sorted by ID. Only an
  explicit :replaces removes an object: no ranking by recency, no guessed
  winner."
  [st]
  (let [rb (replaced-by-index st)]
    (filterv #(not (rb (:id %))) (objects st))))

(defn- thread
  "The IDs joined to `id` by :replaces either way, sorted."
  [st rb id]
  (loop [seen (sorted-set) todo (list id)]
    (if-let [[x & more] (seq todo)]
      (if (or (seen x) (not (object st x)))
        (recur seen more)
        (recur (conj seen x) (concat more (replaces (object st x)) (rb x))))
      (vec seen))))

(defn- in-order
  "IDs `ids`, each after the ones it replaces; ties by ID."
  [st ids]
  (loop [out [] left (apply sorted-set ids)]
    (if (empty? left)
      out
      (let [x (or (first (remove #(some left (replaces (object st %))) left))
                  (first left))]          ; only on a cycle, which open reports
        (recur (conj out x) (disj left x))))))

(defn history
  "The thread of `id`: every object joined to it by :replaces, each after
  the ones it replaces, as {:thread [object] :current [id] :unresolved bool}.
  Unresolved means more than one current object in the thread: competing
  corrections, neither replacing the other."
  [st id]
  (when-not (object st id) (fail (str "No object " id) {:id id}))
  (let [rb (replaced-by-index st)
        t (thread st rb id)
        heads (vec (remove rb t))]
    {:thread (mapv #(object st %) (in-order st t))
     :current heads
     :unresolved (> (count heads) 1)}))

(defn unresolved
  "Every thread with more than one current object, as
  [{:current [id] :replaced [id]}]."
  [st]
  (let [rb (replaced-by-index st)]
    (vec (for [t (distinct (map #(thread st rb %) (mapcat replaces (objects st))))
               :let [heads (remove rb t)]
               :when (next heads)]
           {:current (vec heads) :replaced (filterv rb t)}))))

;; ---------------------------------------------------------------------------
;; Appending

(defn- edn-text [o]
  (binding [*print-namespace-maps* false *print-length* nil *print-level* nil]
    (with-out-str (pprint o))))

(defn- private-dir!
  "Directory `path` inside `root`, created owner-only if missing; never a symlink."
  [root path]
  (when (fs/sym-link? path) (fail (str (fs/relativize root path) " is a symlink; not written through") {}))
  (when-not (fs/directory? path) (fs/create-dirs path {:posix-file-permissions "rwx------"}))
  path)

(defn create!
  "Append object `o` to the store under `root` and return it as read back.
  `o` is a map of EDN data with :id :<kind>/<name>; :kind is added. It is
  written to wiki/<kind>/<name>.clj and never overwrites: throws, writing
  nothing, if the ID exists, a reference or :replaces names nothing, a
  value is not EDN data, or `o` does not fit the type of its kind (see
  oml.types), which is then recorded as its :type."
  [root o]
  (let [st (open root)
        id (:id o)]
    (when-not (map? o) (fail "An object is a map" {}))
    (when-not (qualified-keyword? id) (fail ":id must be a keyword :<kind>/<name>" {:id id}))
    (let [kind (namespace id)
          nm (name id)
          o (assoc o :kind (keyword kind))
          exists #(fail (str id " exists; objects are never overwritten") {:id id})]
      (when-not (and (re-matches kind-re kind) (re-matches name-re nm))
        (fail (str "Bad ID " id ": kind in lowercase letters, digits and hyphens; name in letters, digits and . _ -") {:id id}))
      (when (= "note" kind) (fail "Notes are Markdown files; create! appends EDN objects of other kinds" {:id id}))
      (when (object st id) (exists))
      (let [kinds (conj (set (map :kind (objects st))) (keyword kind))
            all (assoc (:objects st) id o)]
        (when-let [missing (seq (remove all (references kinds o)))]
          (fail (str id " refers to what does not exist: " (str/join " " missing)) {:id id}))
        (when-let [p (replaces-problem all o)] (fail (str id ": " p) {:id id})))
      (let [o (types/check (current st) o)
            text (edn-text o)]
        (when-not (= o (try (edn/read-string text) (catch Exception _ ::unreadable)))
          (fail (str id ": only EDN data can be stored (strings, numbers, keywords, collections, #inst, #uuid)") {:id id}))
        (let [root (:root st)
              dir (private-dir! root (fs/path (private-dir! root (fs/path root "wiki")) kind))
              tmp (fs/create-temp-file {:dir dir :prefix "." :suffix ".tmp"
                                        :posix-file-permissions "rw-------"})]
          ;; Write a dotfile (the reader skips it), then hard-link it into
          ;; place: the link fails if the file exists, and no reader ever
          ;; sees a half-written object.
          (try (spit (str tmp) text :encoding "UTF-8")
               (fs/create-link (fs/path dir (str nm ".clj")) tmp)
               (catch FileAlreadyExistsException _ (exists))
               (finally (fs/delete-if-exists tmp)))
          (object (open root) id))))))

;; ---------------------------------------------------------------------------
;; Groups
;;
;; A store served to several agents is a directory of groups: each top-level
;; directory <root>/<group> is a store of its own in the layout above.
;; Groups do not refer to each other; a viewer sees the union of the groups
;; it may read.

(defn group-dir
  "The directory of group `g` under `root`; throws on a bad group name."
  [root g]
  (when-not (and (string? g) (re-matches kind-re g))
    (fail (str "Bad group name " (pr-str g) ": lowercase letters, digits and hyphens") {:group g}))
  (fs/path root g))

(defn open-groups
  "The union of groups `gs` under `root`, each read on its own:
  {:root :objects :problems :groups {id group}}. A group without a
  directory yet is empty; an ID in two of the groups is a problem."
  [root gs]
  (let [opened (for [g gs :let [dir (group-dir root g)] :when (fs/directory? dir)]
                 [g (open dir)])
        seen (reduce (fn [m [g st]] (reduce #(update %1 %2 (fnil conj []) g) m (keys (:objects st))))
                     {} opened)]
    {:root (str (fs/real-path root))
     :objects (into (sorted-map) (for [[_ st] opened [id o] (:objects st) :when (= 1 (count (seen id)))] [id o]))
     :groups (into {} (for [[id g] seen :when (= 1 (count g))] [id (first g)]))
     :problems (vec (concat (for [[g st] opened p (:problems st)] (str g "/" p))
                            (for [[id g] seen :when (next g)] (str id ": in more than one group: " (str/join ", " g)))))}))

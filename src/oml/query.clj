(ns oml.query
  "Lisp over a store: evaluate arbitrary Clojure code in a SCI sandbox
  where the store functions are the only way out. The code has
  clojure.core, clojure.string, clojure.set and clojure.walk, but no
  files, processes, network or Java classes. Stored objects are data the
  code reads; they are never evaluated.

  The vocabulary, in the user namespace:

    (objects)        every object, sorted by :id
    (object id)      one object, or nil
    (backlinks id)   the objects that refer to id
    (current)        the objects nothing replaces
    (replaced-by id) the IDs of the objects replacing id
    (history id)     {:thread [object] :current [id] :unresolved bool}
    (unresolved)     threads with competing current objects
    (problems)       what was wrong when the store was read
    (create! map)    append an object; never overwrites

  With a grant {:agent :read :write} the store is a directory of groups
  (see oml.store): the code sees the union of the groups it may read, and
  also has

    (whoami)          {:agent :read :write}
    (group-of id)     the group holding object id
    (changes [n])     the latest commits to the readable groups
    (create! map g)   append to writable group g, committed as the agent;
                      (create! map) when only one group is writable

  From a shell, each call is a fresh process:

    bb oml:eval ROOT '(map :id (current))'
    echo '(whoami)' | bb oml:eval ROOT --agent site --read oml --write oml"
  (:require [babashka.fs :as fs]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [oml.history :as history]
            [oml.store :as store]
            [sci.core :as sci]))

(def print-length
  "Items printed of any one collection in a result."
  1000)

(defn- reading
  "The read functions over the store value in atom `st`."
  [st]
  (let [q (fn [f] (fn [& args] (apply f @st args)))]
    {'objects (q store/objects)
     'object (q store/object)
     'backlinks (q store/backlinks)
     'current (q store/current)
     'replaced-by (q store/replaced-by)
     'history (q store/history)
     'unresolved (q store/unresolved)
     'problems (q store/problems)}))

(defn- vocabulary
  "The functions the code sees: the whole store at `root`, or with
  `grant` only what the agent may read and write."
  ([root]
   (let [st (atom (store/open root))]
     (assoc (reading st)
            'create! (fn [o]
                       (let [created (store/create! root o)]
                         (reset! st (store/open root))
                         created)))))
  ([root {:keys [agent read write] :as grant}]
   (let [st (atom (store/open-groups root read))
         fail #(throw (ex-info % {}))]
     (assoc (reading st)
            'whoami (constantly grant)
            'group-of (fn [id] (get-in @st [:groups id]))
            'changes (fn ([] (history/changes root read 20))
                       ([n] (history/changes root read n)))
            'create! (fn create
                       ([o] (if (= 1 (count write))
                              (create o (first write))
                              (fail (str "Name the group: (create! object group); you may write "
                                         (str/join ", " write)))))
                       ([o g]
                        (when-not (some #{g} write) (fail (str agent " may not write the group " g)))
                        (let [dir (store/group-dir root g)
                              _ (fs/create-dirs dir)
                              {:keys [id] :as created} (store/create! dir o)
                              path (str g "/wiki/" (namespace id) "/" (name id) ".clj")]
                          ;; An object exists only once it is in the history.
                          (try (history/record! root [path] agent (str "oml: create " id " in " g))
                               (catch Exception e
                                 (history/forget! root path)
                                 (fs/delete-if-exists (fs/path root path))
                                 (fail (str "Not created, because the change could not be committed: "
                                            (first (str/split-lines (ex-message e)))))))
                          (reset! st (store/open-groups root read))
                          created)))))))

(defn evaluate
  "Evaluate `code` against the store at `root`, with `grant` if given.
  Returns the text the code printed, then the value it returned, as EDN."
  ([root code] (evaluate root code nil))
  ([root code grant]
   ;; SCI evaluates in the namespace named by the caller's *ns*: name the
   ;; one that holds the vocabulary.
   (binding [*ns* (create-ns 'user) *print-length* print-length *print-namespace-maps* false]
     (with-out-str
       ;; The sandbox prints to this *out*; print the value here too, since a
       ;; lazy value may print as it is realized.
       (pprint (sci/eval-string code {:namespaces {'user (if grant (vocabulary root grant) (vocabulary root))}}))))))

(defn- parse-args
  "[{:agent :read :write} code] from --flag value pairs, then optional code."
  [args]
  (loop [opts {} [a b & more :as args] args]
    (if (and a (str/starts-with? a "--"))
      (recur (assoc opts (keyword (subs a 2)) b) more)
      [opts a])))

(defn- groups [s] (if (str/blank? s) [] (str/split s #",")))

;; bb oml:eval ROOT [--agent NAME --read G,.. --write G,..] [CODE]: evaluate
;; CODE, or stdin, and print the result. Exit 1, with the message on stderr,
;; if the code throws.
(defn -main [& [root & args]]
  (when-not root
    (binding [*out* *err*]
      (println "Usage: bb oml:eval ROOT [--agent NAME --read G,.. --write G,..] [CODE]; without CODE, read it from stdin"))
    (System/exit 2))
  (let [[opts code] (parse-args args)
        grant (when (:agent opts)
                {:agent (:agent opts) :read (groups (:read opts)) :write (groups (:write opts))})]
    (try
      (print (evaluate root (or code (slurp *in*)) grant))
      (flush)
      (catch Exception e
        (binding [*out* *err*] (println (str "Error: " (ex-message e))))
        (System/exit 1)))))

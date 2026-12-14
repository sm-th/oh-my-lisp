(ns oml.history
  "The history of a store, kept in Git: one commit per change, authored by
  whoever made it. Nothing else in OML calls git."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(defn- git
  "Run git in `dir` and return its output; throw with git's message on failure."
  [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true}
                                      "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " (take 2 args)) ": " (str/trim err)) {:args args})))
    out))

(defn ensure-repo!
  "Make `root` a Git repository if it is not inside one yet."
  [root]
  (let [{:keys [exit]} (p/shell {:dir (str root) :out :string :err :string :continue true}
                                "git" "rev-parse" "--is-inside-work-tree")]
    (when-not (zero? exit)
      (git root "init" "-q" "-b" "main"))))

(defn record!
  "Commit `paths` (relative to `root`) with `message`, authored by `author`;
  the committer is the OML service. Returns the short commit hash."
  [root paths author message]
  (apply git root "add" "--" paths)
  (apply git root "-c" "user.name=oml" "-c" "user.email=oml@localhost"
         "commit" "-q" "--author" (str author " <" author "@oml.local>") "-m" message "--" paths)
  (str/trim (git root "rev-parse" "--short" "HEAD")))

(defn forget!
  "Unstage `path` (relative to `root`) after a commit that failed."
  [root path]
  (git root "rm" "-q" "--cached" "--ignore-unmatch" "--" path))

(defn changes
  "The latest `n` commits that touched `dirs` under `root`, newest first:
  [{:commit :date :author :change}]."
  [root dirs n]
  (let [{:keys [exit]} (p/shell {:dir (str root) :out :string :err :string :continue true}
                                "git" "rev-parse" "--verify" "-q" "HEAD")]
    (if-not (zero? exit)
      []
      (->> (apply git root "log" (str "-n" n) "--format=%h%x09%aI%x09%an%x09%s" "--" dirs)
           str/split-lines
           (remove str/blank?)
           (mapv #(zipmap [:commit :date :author :change] (str/split % #"\t" 4)))))))

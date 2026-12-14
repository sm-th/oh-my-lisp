(ns store-demo
  "The synthetic correction case, end to end: `bb oml:demo [ROOT]`.

  A Markdown field note says \"Consider moving the demo to Friday.\" The
  agent records \"Friday is confirmed.\" Sam then says \"Friday was a
  suggestion; the date is still open.\", replacing the agent's inference.
  Every step is Lisp run by a separate `bb oml:eval` process, so each read
  starts from the files alone. The run ends with a table of expected and
  actual results and exits 1 if any differ.

  ROOT, if given, must not exist yet and is kept for inspection; by default
  a temporary root is used and deleted."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def fixture "examples/store/field-note.md")

(defn- eval!
  "Run `code` with `bb oml:eval root` in a fresh process and print the call.
  Returns {:exit :value :err}."
  [root code]
  (let [{:keys [exit out err]} @(p/process ["bb" "oml:eval" root code] {:out :string :err :string})]
    (println "$ bb oml:eval $ROOT" (str "'" code "'"))
    (print (if (zero? exit) out err))
    {:exit exit :err err :value (when (zero? exit) (edn/read-string out))}))

(def suggestion
  {:id :statement/friday-suggested :said-by "Sam" :recorded-by "agent"
   :quote "Consider moving the demo to Friday."
   :text "Sam proposes Friday for the demo; no date is set."
   :based-on [:note/field-note]})

(def room
  {:id :statement/demo-room :said-by "Sam" :recorded-by "agent"
   :quote "The demo is in room 4."
   :text "The demo takes place in room 4."
   :based-on [:note/field-note]})

(def inference
  {:id :statement/friday-confirmed :said-by "agent" :recorded-by "agent"
   :quote "Friday is confirmed."
   :text "The agent took the field note to fix the demo on Friday."
   :based-on [:note/field-note]})

(def correction
  {:id :statement/friday-open :said-by "Sam" :recorded-by "agent"
   :quote "Friday was a suggestion; the date is still open."
   :text "Friday was only proposed; the demo date is not set."
   :based-on [:statement/friday-suggested]
   :replaces :statement/friday-confirmed})

(defn- create [o] (str "(:id (create! " (pr-str o) "))"))

(defn run
  "Run the case in store directory `root`; return the checks as
  [description expected actual]."
  [root]
  (let [room-file (fs/path root "wiki" "statement" "demo-room.clj")
        _ (fs/copy fixture (fs/path root "field-note.md"))
        _ (println "\n# A Markdown note; three statements recorded\n")
        listed (:value (eval! root "(map (juxt :id :kind) (objects))"))
        _ (doseq [o [suggestion room inference]] (eval! root (create o)))
        _ (println "\n# Before the correction\n")
        before (:value (eval! root "(map :id (current))"))
        room-before (vec (fs/read-all-bytes room-file))
        _ (println "\n# Sam's correction replaces the agent's inference\n")
        _ (eval! root (create correction))
        _ (println "\n# After the correction\n")
        after (:value (eval! root "(map :id (current))"))
        replaced (:value (eval! root "(replaced-by :statement/friday-confirmed)"))
        unresolved (:value (eval! root "(unresolved)"))
        hist (:value (eval! root "(let [h (history :statement/friday-confirmed)] [(map :id (:thread h)) (:current h)])"))
        agent-said (:value (eval! root "((juxt :said-by :recorded-by :based-on) (object :statement/friday-confirmed))"))
        kept (:value (eval! root (str "(let [s (object :statement/friday-suggested)] "
                                      "[(:said-by s) (:quote s) (:based-on s) "
                                      "(clojure.string/includes? (:text (object :note/field-note)) (:quote s))])")))
        cited (:value (eval! root "(map :id (backlinks :statement/friday-suggested))"))
        confirmed (:value (eval! root "(map :id (filter #(re-find #\"(?i)confirmed\" (str (:quote %))) (current)))"))
        source (:value (eval! root "(:text (object :note/field-note))"))
        _ (println "\n# Rejected calls\n")
        overwrite (eval! root (create (assoc inference :quote "Friday is the date.")))
        dangling (eval! root (create {:id :statement/dangling :said-by "Sam" :recorded-by "agent"
                                      :quote "x" :text "x" :based-on [:statement/missing]}))
        reads-files (eval! root "(slurp \"field-note.md\")")]
    [["objects before any statement" [[:note/field-note :note]] listed]
     ["current before the correction"
      [:note/field-note :statement/demo-room :statement/friday-confirmed :statement/friday-suggested] before]
     ["current after the correction"
      [:note/field-note :statement/demo-room :statement/friday-open :statement/friday-suggested] after]
     ["the inference is replaced, and by what" [:statement/friday-open] replaced]
     ["unresolved threads" [] unresolved]
     ["history of the inference, in order; current"
      [[:statement/friday-confirmed :statement/friday-open] [:statement/friday-open]] hist]
     ["the inference is the agent's, from the field note" ["agent" "agent" [:note/field-note]] agent-said]
     ["the suggestion stays current, quoted from its source"
      ["Sam" "Consider moving the demo to Friday." [:note/field-note] true] kept]
     ["citing the suggestion does not replace it" [:statement/friday-open] cited]
     ["current statements asserting a confirmed date" [] confirmed]
     ["the unrelated fact's file is unchanged" true (= room-before (vec (fs/read-all-bytes room-file)))]
     ["source text kept exactly" true (= (slurp fixture) source)]
     ["code in the source stays inert (no pwned.txt)" [false false]
      [(fs/exists? (fs/path root "pwned.txt")) (fs/exists? "pwned.txt")]]
     ["overwrite rejected" [1 true] [(:exit overwrite) (str/includes? (:err overwrite) "never overwritten")]]
     ["reference to nothing rejected" [1 true]
      [(:exit dangling) (str/includes? (:err dangling) "does not exist: :statement/missing")]]
     ["a query cannot read files" [1 true]
      [(:exit reads-files) (str/includes? (:err reads-files) "Unable to resolve symbol: slurp")]]]))

(defn -main [& [dir]]
  (when (and dir (fs/exists? dir))
    (binding [*out* *err*] (println "ROOT must not exist yet:" dir))
    (System/exit 2))
  (let [root (str (if dir (fs/create-dirs dir) (fs/create-temp-dir {:prefix "oml-store-"})))
        checks (try (run root) (finally (when-not dir (fs/delete-tree root))))
        failed (remove (fn [[_ expected actual]] (= expected actual)) checks)]
    (println "\n# Expected and actual\n")
    (doseq [[what expected actual] checks]
      (println (if (= expected actual) "PASS" "FAIL") what)
      (println "     expected" (pr-str expected))
      (println "     actual  " (pr-str actual)))
    (println (str "\n" (- (count checks) (count failed)) " passed, " (count failed) " failed"
                  (when dir (str "; store kept in " dir))))
    (System/exit (if (seq failed) 1 0))))

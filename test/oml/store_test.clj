(ns oml.store-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [oml.mcp :as mcp]
            [oml.query :as query]
            [oml.store :as store]))

(defn- root
  "A fresh store root holding `files`, {relative-path text}."
  [files]
  (let [dir (str (fs/create-temp-dir))]
    (doseq [[path text] files]
      (fs/create-dirs (fs/parent (fs/path dir path)))
      (spit (str (fs/path dir path)) text))
    dir))

(defn- obj [id & {:as more}]
  (pr-str (merge {:id id :kind (keyword (namespace id))} more)))

(defn- ids [objects] (mapv :id objects))

(defmacro ^:private rejects [re & body]
  `(is (~'thrown-with-msg? clojure.lang.ExceptionInfo ~re ~@body)))

(deftest an-explicit-existing-root-is-required
  (rejects #"no default store" (store/open nil))
  (rejects #"no default store" (store/open " "))
  (rejects #"not a directory" (store/open (str (fs/path (fs/create-temp-dir) "missing")))))

(deftest markdown-anywhere-and-objects-in-wiki
  (let [md "# Plan\r\nKeep  trailing spaces  \n#=(spit \"pwned.txt\" 1)\n"
        dir (root {"README.md" "no heading"
                   "editorial/plan.md" md
                   "tool.clj" "(System/exit 1)"
                   ".hidden/x.md" "skipped"
                   "wiki/book/sicp.clj" (obj :book/sicp :by [:person/abelson] :note "(System/exit 1)")
                   "wiki/person/abelson.clj" (obj :person/abelson)})
        st (store/open dir)]
    (is (= [] (store/problems st)))
    (is (= [:book/sicp :note/README :note/editorial-plan :person/abelson] (ids (store/objects st)))
        "scripts and dotfiles are not objects")
    (is (= {:id :note/editorial-plan :kind :note :path "editorial/plan.md" :title "Plan" :text md}
           (store/object st :note/editorial-plan))
        "Markdown is kept byte for byte, never run")
    (is (= "README" (:title (store/object st :note/README))))
    (is (= [:book/sicp] (ids (store/backlinks st :person/abelson))))
    (is (not (fs/exists? (fs/path dir "pwned.txt"))))))

(deftest problems-are-reported-and-the-rest-stays-usable
  (let [outside (root {"secret.md" "secret"})
        dir (root {"wiki/book/ok.clj" (obj :book/ok)
                   "wiki/book/eval.clj" "{:id :book/eval :kind :book :x #=(spit \"pwned.txt\" 1)}"
                   "wiki/book/moved.clj" (obj :book/elsewhere)
                   "wiki/book/kind.clj" (pr-str {:id :book/kind :kind :person})
                   "wiki/book/two.clj" "{:id :book/two :kind :book} {}"
                   "wiki/book/dangling.clj" (obj :book/dangling :about :book/none)
                   "wiki/book/a.clj" (obj :book/a :replaces :book/b)
                   "wiki/book/b.clj" (obj :book/b :replaces :book/a)
                   "a/b-c.md" "x" "a-b/c.md" "y"})
        _ (fs/create-sym-link (fs/path dir "linked.md") (fs/path outside "secret.md"))
        st (store/open dir)
        problems (str/join "\n" (store/problems st))]
    (doseq [re [#"wiki/book/eval.clj: unreadable EDN"
                #"wiki/book/moved.clj: :id must be :book/moved"
                #"wiki/book/kind.clj: :kind must be :book"
                #"wiki/book/two.clj: must hold exactly one map"
                #":book/dangling: refers to :book/none, which does not exist"
                #":note/a-b-c: one ID, several files: a/b-c.md, a-b/c.md"
                #"linked.md: a symlink, not followed"
                #"replacement cycle"]]
      (is (re-find re problems) (str re)))
    (is (some #{:book/ok} (ids (store/objects st))))
    (is (not (fs/exists? (fs/path dir "pwned.txt"))))))

(deftest create-only-appends
  (let [dir (root {"note.md" "x" "wiki/person/sam.clj" (obj :person/sam)})
        o (store/create! dir {:id :idea/x :from :note/note :by [:person/sam] :text "x"})
        file (str (fs/path dir "wiki/idea/x.clj"))
        written (slurp file)]
    (is (= {:id :idea/x :kind :idea :from :note/note :by [:person/sam] :text "x"} o) ":kind is added")
    (is (= o (store/object (store/open dir) :idea/x)))
    (rejects #":idea/x exists" (store/create! dir {:id :idea/x :text "other"}))
    (is (= written (slurp file)) "a rejected overwrite leaves the file alone")
    (rejects #"refers to what does not exist: :person/none" (store/create! dir {:id :idea/y :by :person/none}))
    (rejects #"replaces what does not exist: :gone/none" (store/create! dir {:id :idea/y :replaces :gone/none}))
    (rejects #"only EDN data" (store/create! dir {:id :idea/y :f inc}))
    (rejects #"Notes are Markdown" (store/create! dir {:id :note/y}))
    (rejects #":id must be a keyword" (store/create! dir {:id "idea/y"}))
    (rejects #"Bad ID" (store/create! dir {:id :Idea/y}))
    (is (= ["x.clj"] (map (comp str fs/file-name) (fs/list-dir (fs/path dir "wiki/idea"))))
        "rejected calls write nothing, not even a temporary file")
    (testing "never through a symlink"
      (let [outside (str (fs/create-temp-dir))]
        (fs/create-sym-link (fs/path dir "wiki/link") outside)
        (rejects #"is a symlink" (store/create! dir {:id :link/y}))
        (is (empty? (fs/list-dir outside)))))))

(deftest a-type-checks-what-create-appends
  (let [dir (root {"wiki/person/sam.clj" (obj :person/sam)})
        code '(fn [s] (re-matches (re-pattern "[A-Z]{3}") s))
        item-type {:id :type/item :for :item
                   :required {:title :string :owner [:ref :person]}
                   :optional {:code [:fn code]}}]
    (is (= {:id :idea/free :kind :idea} (store/create! dir {:id :idea/free})) "an untyped kind is unchecked")
    (store/create! dir item-type)
    (is (= {:id :item/a :kind :item :title "A" :owner :person/sam :code "ABC" :type :type/item}
           (store/create! dir {:id :item/a :title "A" :owner :person/sam :code "ABC"}))
        "a fitting object records its type")
    (rejects #"missing :title" (store/create! dir {:id :item/b :owner :person/sam}))
    (rejects #":owner must be \[:ref :person\], not \"sam\"" (store/create! dir {:id :item/b :title "B" :owner "sam"}))
    (rejects #":code must be \[:fn" (store/create! dir {:id :item/b :title "B" :owner :person/sam :code "abc"}))
    (is (not (fs/exists? (fs/path dir "wiki/item/b.clj"))) "a misfit writes nothing")
    (testing "a type is itself checked"
      (rejects #"already has the type :type/item" (store/create! dir (assoc item-type :id :type/rival)))
      (rejects #"unknown shape \[:nope\]" (store/create! dir {:id :type/other :for :other :required {:x [:nope]}}))
      (rejects #"Unable to resolve symbol: slurp"
               (store/create! dir {:id :type/other :for :other :required {:x [:fn '(fn [p] (slurp p))]}})))
    (testing "a new version replaces the type; older objects stay as written"
      (store/create! dir (-> item-type (assoc :id :type/item-2 :replaces :type/item)
                             (assoc-in [:required :code] [:fn code])))
      (rejects #"missing :code" (store/create! dir {:id :item/c :title "C" :owner :person/sam}))
      (is (= :type/item-2 (:type (store/create! dir {:id :item/c :title "C" :owner :person/sam :code "XYZ"}))))
      (is (= :type/item (:type (store/object (store/open dir) :item/a))))
      (is (empty? (store/problems (store/open dir)))))))

(deftest only-explicit-replacement-leaves-the-current-view
  (let [dir (root {})
        add #(store/create! dir %)]
    (add {:id :claim/a})
    (add {:id :claim/fix-1 :replaces :claim/a})
    (add {:id :claim/fix-2 :replaces :claim/a :based-on [:claim/fix-1]})
    (add {:id :claim/other})
    (let [st (store/open dir)]
      (is (= [:claim/fix-1 :claim/fix-2 :claim/other] (ids (store/current st)))
          "citing an object does not replace it")
      (is (= [{:current [:claim/fix-1 :claim/fix-2] :replaced [:claim/a]}] (store/unresolved st)))
      (is (:unresolved (store/history st :claim/a))))
    (testing "an object replacing both reconciles the thread"
      (add {:id :claim/settled :replaces [:claim/fix-1 :claim/fix-2]})
      (let [st (store/open dir)]
        (is (= [:claim/other :claim/settled] (ids (store/current st))))
        (is (= [] (store/unresolved st)))
        (is (= {:thread [:claim/a :claim/fix-1 :claim/fix-2 :claim/settled]
                :current [:claim/settled] :unresolved false}
               (update (store/history st :claim/fix-2) :thread ids)))))))

(deftest lisp-against-the-store
  (let [dir (root {"call.md" "# Call\nIdeas came up."})]
    (is (= "hi\n(:idea/a)\n"
           (query/evaluate dir "(println \"hi\") (create! {:id :idea/a :from :note/call}) (map :id (backlinks :note/call))"))
        "printed text, then the value; a write is visible to the same code")
    (is (= "(:idea/a :note/call)\n" (query/evaluate dir "(map :id (objects))")) "and to a later call")
    (doseq [code ["(slurp \"call.md\")" "(spit \"x\" 1)" "(java.io.File. \"/\")" "(System/exit 1)"]]
      (is (thrown? Exception (query/evaluate dir code)) code))))

(deftest the-store-over-mcp
  (let [dir (root {"call.md" "# Call"})
        proc (p/process ["bb" "oml:mcp" dir] {:err :inherit})
        in (io/writer (:in proc))
        out (io/reader (:out proc))
        send! (fn [m] (.write in (str (json/generate-string (assoc m :jsonrpc "2.0")) "\n")) (.flush in))
        call! (fn [id m] (send! (assoc m :id id)) (json/parse-string (.readLine out) true))]
    (try
      (is (= "oml" (get-in (call! 1 {:method "initialize"
                                      :params {:protocolVersion "2025-06-18" :capabilities {}
                                               :clientInfo {:name "test" :version "0"}}})
                           [:result :serverInfo :name])))
      (send! {:method "notifications/initialized"})
      (is (= ["eval"] (map :name (get-in (call! 2 {:method "tools/list"}) [:result :tools]))))
      (is (= {:content [{:type "text" :text "(\"Call\")\n"}] :isError false}
             (:result (call! 3 {:method "tools/call"
                                :params {:name "eval" :arguments {:code "(map :title (objects))"}}}))))
      (let [r (:result (call! 4 {:method "tools/call" :params {:name "eval" :arguments {:code "(slurp \"x\")"}}}))]
        (is (:isError r))
        (is (str/includes? (get-in r [:content 0 :text]) "Unable to resolve symbol: slurp")))
      (finally (.close in) (p/destroy-tree proc)))
    (testing "a runaway evaluation is killed"
      (with-redefs [mcp/timeout-ms 1000]
        (is (= {:error? true :text "Timed out after 1s; the evaluation was killed."}
               (mcp/call [dir] "(loop [] (recur))")))))))

(deftest the-correction-case-across-processes
  (let [{:keys [exit out err]} @(p/process ["bb" "oml:demo"] {:out :string :err :string})]
    (is (zero? exit) (str out err))
    (is (str/includes? out " passed, 0 failed"))))

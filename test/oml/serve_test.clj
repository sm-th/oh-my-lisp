(ns oml.serve-test
  (:require [babashka.fs :as fs]
            [babashka.http-client :as hc]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [oml.history :as history]
            [oml.query :as query]
            [oml.serve :as serve]
            [oml.store :as store]
            [org.httpkit.server :as http]))

(defn- store-root
  "A Git store of groups holding `files`, {relative-path text}, committed by the owner."
  [files]
  (let [root (str (fs/create-temp-dir))]
    (doseq [[path text] files]
      (fs/create-dirs (fs/parent (fs/path root path)))
      (spit (str (fs/path root path)) text))
    (history/ensure-repo! root)
    (history/record! root (vec (keys files)) "owner" "seed")
    root))

(defn- last-commit [root]
  (str/trim (:out (p/shell {:dir root :out :string} "git" "log" "-1" "--format=%an|%s"))))

(deftest agents-see-and-write-only-their-groups
  (let [root (store-root {"oml/wiki/task/site.clj" (pr-str {:id :task/site :kind :task :title "Site"})
                          "oml/notes.md" "# Notes"
                          "secret/wiki/fact/x.clj" (pr-str {:id :fact/x :kind :fact})
                          "oml/wiki/convention/work.clj" (pr-str {:id :convention/work :kind :convention
                                                                  :title "Work" :rules ["Take a task first."]})
                          "secret/wiki/convention/hidden.clj" (pr-str {:id :convention/hidden :kind :convention
                                                                       :rules ["Secret rule."]})})
        token (serve/account! root "site" ["oml"] ["oml"])
        server (serve/start! root 0)
        url (str "http://127.0.0.1:" (http/server-port server) "/mcp")
        post (fn [tok msg]
               (hc/post url {:throw false
                             :headers (cond-> {"Content-Type" "application/json"}
                                        tok (assoc "Authorization" (str "Bearer " tok)))
                             :body (json/generate-string (assoc msg :jsonrpc "2.0"))}))
        rpc (fn [tok id method params]
              (json/parse-string (:body (post tok {:id id :method method :params params})) true))
        eval! (fn [tok code]
                (:result (rpc tok 9 "tools/call" {:name "eval" :arguments {:code code}})))
        text #(get-in % [:content 0 :text])]
    (try
      (testing "a token identifies the agent"
        (is (= 401 (:status (post nil {:id 1 :method "ping"}))))
        (is (= 401 (:status (post "wrong" {:id 1 :method "ping"}))))
        (is (= 405 (:status (hc/get url {:throw false :headers {"Authorization" (str "Bearer " token)}}))))
        (let [said (get-in (rpc token 1 "initialize" {:protocolVersion "2025-06-18"}) [:result :instructions])]
          (is (str/starts-with? said "You are the agent site in a shared OML store. You may read the groups oml and write oml."))
          (is (str/includes? said ":convention/work in the group oml: Work\n- Take a task first.")
              "the conventions in the store are what the agent is told")
          (is (not (str/includes? said "Secret rule.")) "but only those of its groups"))
        (is (= 202 (:status (post token {:method "notifications/initialized"})))))
      (testing "only readable groups are visible"
        (is (= "{:agent \"site\", :read [\"oml\"], :write [\"oml\"]}\n" (text (eval! token "(whoami)"))))
        (is (= "(:convention/work :note/notes :task/site)\n" (text (eval! token "(map :id (objects))"))))
        (is (= "nil\n" (text (eval! token "(object :fact/x)")))))
      (testing "a write is a commit authored by the agent"
        (is (= ":task/landing\n" (text (eval! token "(:id (create! {:id :task/landing :about :task/site}))"))))
        (is (fs/exists? (fs/path root "oml/wiki/task/landing.clj")))
        (is (= "site|oml: create :task/landing in oml" (last-commit root)))
        (let [r (eval! token "(create! {:id :fact/y :kind :fact} \"secret\")")]
          (is (:isError r))
          (is (str/includes? (text r) "site may not write the group secret")))
        (is (= ["oml: create :task/landing in oml" "seed"]
               (map :change (read-string (text (eval! token "(changes)")))))
            "changes to the admin group, such as the account itself, stay hidden"))
      (testing "connecting again replaces the account and its token"
        (let [fresh (serve/account! root "site" ["oml"] [])]
          (is (= 401 (:status (post token {:id 1 :method "ping"}))))
          (is (= "{:agent \"site\", :read [\"oml\"], :write []}\n" (text (eval! fresh "(whoami)"))))
          (testing "and a replacing account with :revoked ends access"
            (store/create! (store/group-dir root "admin")
                           {:id :agent/site-revoked :name "site" :replaces :agent/site-2 :revoked true})
            (is (= 401 (:status (post fresh {:id 1 :method "ping"})))))))
      (finally (http/server-stop! server)))))

(deftest a-write-that-cannot-be-committed-leaves-nothing
  (let [root (store-root {"oml/wiki/task/a.clj" (pr-str {:id :task/a :kind :task})})
        hooks (str (fs/create-temp-dir))
        grant {:agent "site" :read ["oml"] :write ["oml"]}]
    (spit (str hooks "/pre-commit") "#!/bin/sh\necho refused >&2\nexit 1\n")
    (fs/set-posix-file-permissions (str hooks "/pre-commit") "rwxr-xr-x")
    (p/shell {:dir root} "git" "config" "core.hooksPath" hooks)
    (is (thrown-with-msg? Exception #"Not created, because the change could not be committed"
                          (query/evaluate root "(create! {:id :task/b})" grant)))
    (is (not (fs/exists? (fs/path root "oml/wiki/task/b.clj"))))
    (is (= "" (str/trim (:out (p/shell {:dir root :out :string} "git" "status" "--porcelain")))))
    (is (= "[:task/a]\n" (query/evaluate root "(mapv :id (objects))" grant)))))

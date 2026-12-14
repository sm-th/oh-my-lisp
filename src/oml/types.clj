(ns oml.types
  "Types of objects. A store may hold, for a kind, one current object of
  kind :type saying which fields an object of that kind must and may have,
  and the shape of each:

    {:id :type/statement :kind :type :for :statement
     :required {:said-by :string :quote :string :session [:ref :session]}
     :optional {:about [:or :id [:many :id]]}}

  oml.store/create! checks each new object of a typed kind against the
  current type of its kind, refuses it with the reasons if it does not fit,
  and records the type it was checked by as :type. Fields the type does
  not name are allowed. A new version of a type is a :type object that
  :replaces the old one; objects made by an older version stay as written.

  A shape is data, checked here, or a function, run in a SCI sandbox:

    :any :string :keyword :boolean :number :integer
    :id              an object ID: a qualified keyword
    [:ref k ..]      an ID of one of the kinds k, such as :session
    [:many s]        a vector of values of shape s
    [:or s ..]       a value of any of the shapes
    [:one-of v ..]   one of the values
    [:fn form]       (f value) is truthy, f being what `form` evaluates to:
                     a Clojure function written as EDN, for example
                     (fn [s] (re-matches (re-pattern \"[a-z-]+\") s)).
                     It sees clojure.core only: no store, files, network
                     or Java. If it throws, the value does not fit."
  (:require [clojure.string :as str]
            [sci.core :as sci]))

(defn- fail [o msg] (throw (ex-info (str (:id o) ": " msg) {:id (:id o)})))

(def ^:private simple
  {:any any? :string string? :keyword keyword? :boolean boolean?
   :number number? :integer integer? :id qualified-keyword?})

(def ^:private sandboxed-fn
  "The function `form` evaluates to in a fresh SCI sandbox; throws if it
  is not a function."
  (memoize
   (fn [form]
     (let [f (sci/eval-string (pr-str form))]
       (when-not (fn? f) (throw (ex-info (str (pr-str form) " is not a function") {})))
       f))))

(defn- shape-problem
  "Why `shape` is not a shape, or nil."
  [shape]
  (if (simple shape)
    nil
    (let [[head & args] (when (vector? shape) shape)]
      (case head
        :ref (when-not (and (seq args) (every? simple-keyword? args))
               "[:ref k ..] takes kinds as keywords, such as :session")
        :many (if (= 1 (count args)) (shape-problem (first args)) "[:many s] takes one shape")
        :or (if (seq args) (some shape-problem args) "[:or s ..] takes shapes")
        :one-of (when-not (seq args) "[:one-of v ..] takes values")
        :fn (if (= 1 (count args))
              (try (sandboxed-fn (first args)) nil
                   (catch Exception e (str "[:fn form]: " (ex-message e))))
              "[:fn form] takes one form")
        (str "unknown shape " (pr-str shape))))))

(defn- fits? [shape v]
  (if-let [p (simple shape)]
    (p v)
    (let [[head & args] shape]
      (case head
        :ref (boolean (and (qualified-keyword? v) (some #{(keyword (namespace v))} args)))
        :many (and (vector? v) (every? #(fits? (first args) %) v))
        :or (boolean (some #(fits? % v) args))
        :one-of (contains? (set args) v)
        :fn (boolean (try ((sandboxed-fn (first args)) v) (catch Exception _ false)))))))

(defn- type-problem
  "Why object `t` of kind :type is not a valid type, or nil."
  [{:keys [required optional] :as t}]
  (cond
    (not (simple-keyword? (:for t))) ":for must name a kind, such as :statement"
    (= :type (:for t)) "types are not typed"
    (not (every? map? (remove nil? [required optional]))) ":required and :optional must be maps of field to shape"
    :else (some (fn [[field shape]]
                  (if (keyword? field)
                    (some->> (shape-problem shape) (str field ": "))
                    (str "field " (pr-str field) " is not a keyword")))
                (concat required optional))))

(defn- misfits
  "Why object `o` does not fit type `t`: [message]."
  [t o]
  (vec (concat
        (for [[field shape] (:required t)
              :let [p (cond (not (contains? o field)) (str "missing " field)
                            (not (fits? shape (o field))) (str field " must be " (pr-str shape) ", not " (pr-str (o field))))]
              :when p]
          p)
        (for [[field shape] (:optional t)
              :when (and (contains? o field) (not (fits? shape (o field))))]
          (str field " must be " (pr-str shape) ", not " (pr-str (o field)))))))

(defn- types-for [current kind]
  (filter #(and (= :type (:kind %)) (= kind (:for %))) current))

(defn check
  "Object `o`, with :kind set, as create! should write it among `current`,
  the current objects of its store: with :type naming the type it fits,
  if its kind has one. Throws with the reasons if `o` does not fit; if `o`
  is a type that is not valid; or if it is a second current type of a kind
  that does not replace the first."
  [current o]
  (when (= :type (:kind o))
    (when-let [p (type-problem o)] (fail o p))
    (let [r (:replaces o)
          replaced (set (if (keyword? r) [r] r))]
      (when-let [rivals (seq (remove (comp replaced :id) (types-for current (:for o))))]
        (fail o (str (:for o) " already has the type " (str/join ", " (map :id rivals))
                     "; a new version replaces it")))))
  (let [[t & more] (types-for current (:kind o))]
    (cond
      (nil? t) o
      more (fail o (str (:kind o) " has competing types: " (str/join ", " (map :id (cons t more)))))
      (type-problem t) (fail o (str (:id t) " is not a valid type: " (type-problem t)))
      (and (contains? o :type) (not= (:id t) (:type o)))
      (fail o (str ":type is " (pr-str (:type o)) ", but the type of " (:kind o) " is " (:id t)))
      :else (if-let [ps (seq (misfits t o))]
              (fail o (str "does not fit " (:id t) ": " (str/join "; " ps)))
              (assoc o :type (:id t))))))

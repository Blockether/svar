;; Generate the runtime catalog from the checked-in models.dev snapshot.
(require '[charred.api :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[com.blockether.svar.internal.modelsdev :as modelsdev])

(defn write-edn
  [file heading rows ending]
  (with-open [out (io/writer file :encoding "UTF-8")]
    (binding [*out* out *print-length* nil *print-level* nil]
      (println heading)
      (doseq [[k v] rows] (prn k v))
      (println ending))))

(defn add-facts
  [acc {:keys [id family release_date]}]
  (if (string? id)
    (update acc (modelsdev/model-key id)
            (fn [{:keys [families] old-date :release-date}]
              {:families (cond-> (or families (sorted-set))
                           (string? family) (conj family))
               :release-date (if (and release_date (or (nil? old-date) (neg? (compare release_date old-date))))
                               release_date
                               old-date)}))
    acc))

(defn provider-file
  [dir id]
  (let [n (str (symbol id))]
    (when-not (re-matches #"[a-z0-9][a-z0-9._-]*" n)
      (throw (ex-info "Invalid provider id" {:id id})))
    (io/file dir "providers" (str n ".edn"))))

(let [[snapshot output] *command-line-args*
      dir (io/file output)
      index (io/file dir "providers.edn")
      raw (with-open [in (io/reader snapshot :encoding "UTF-8")]
            (into (sorted-map) (json/read-json in :key-fn keyword)))
      ids (keys raw)]
  (.mkdirs (io/file dir "providers"))
  (run! #(provider-file dir %) ids)
  (doseq [[id entry] raw]
    (let [models (into (sorted-map)
                       (map (fn [m]
                              (let [model (modelsdev/normalize-model m)]
                                [(:name model) model])))
                       (vals (:models entry)))
          meta (select-keys entry [:id :env :api :name :doc :npm])]
      (write-edn (provider-file dir id) (str "{:meta " (pr-str meta) "\n :models {") models "}}")))
  (let [facts (reduce (fn [acc entry]
                        (reduce add-facts acc
                                (vals (:models entry))))
                      (sorted-map)
                      (vals raw))]
    (write-edn (io/file dir "model-facts.edn") "{" facts "}"))
  (when (.exists index)
    (doseq [id (edn/read-string (slurp index))
            :when (not (contains? raw id))]
      (io/delete-file (provider-file dir id) true)))
  (spit index (str (pr-str (vec ids)) "\n")))

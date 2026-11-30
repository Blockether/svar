(ns com.blockether.svar.internal.modelsdev-test
  "Lookups in the bundled models.dev catalog."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [lazytest.core :refer [defdescribe expect it]]
            [com.blockether.svar.internal.modelsdev :as modelsdev]))

(defn- catalog-of [model-id] (delay {:acme (delay {:models {model-id {:name model-id}}})}))

(defdescribe provider-models-test
             (it "reads the models of a new catalog value again"
                 (with-redefs [modelsdev/catalog (catalog-of "old")]
                   (expect (= #{"old"} (set (keys (modelsdev/provider-models :acme))))))
                 (with-redefs [modelsdev/catalog (catalog-of "new")]
                   (expect (= #{"new"} (set (keys (modelsdev/provider-models :acme)))))))
             (it "returns no models for a provider that the catalog does not list"
                 (with-redefs [modelsdev/catalog (catalog-of "m-1")]
                   (expect (= {} (modelsdev/provider-models :unknown))))))

(defdescribe
  normalize-model-limits-test
  ;; models.dev lists `limit: {context: 0, output: 0}` for image and video models. The Vis
  ;; model catalog sent `output_limit: 0`, and the SDK refused the whole list.
  (it "drops a token limit that is not positive"
      (let [model (modelsdev/normalize-model {:id "img" :limit {:context 0 :input 0 :output 0}})]
        (expect (= {:name "img"} (select-keys model [:name :context :input-limit :output-limit])))))
  (it "keeps positive token limits"
      (expect (= {:context 8192 :input-limit 4096 :output-limit 1024}
                 (select-keys (modelsdev/normalize-model
                                {:id "m" :limit {:context 8192 :input 4096 :output 1024}})
                              [:context :input-limit :output-limit])))))

(defdescribe
  bundled-catalog-test
  (it "serves metadata and normalized models from the current snapshot for every provider"
      (let [raw (with-open [r (io/reader (io/resource "models.dev.json") :encoding "UTF-8")]
                  (json/read-json r :key-fn keyword))]
        (expect (= (set (keys raw)) (set (keys @modelsdev/catalog))))
        (doseq [[id entry] raw]
          (expect (= (select-keys entry [:id :env :api :name :doc :npm])
                     (modelsdev/provider-meta id))
                  (str id))
          (expect (= (into {}
                           (map (juxt :name identity))
                           (map modelsdev/normalize-model (vals (:models entry))))
                     (modelsdev/provider-models id))
                  (str id)))
        (let [rows (for [[_ entry] raw
                         [_ model] (:models entry)
                         :when (string? (:id model))]

                     model)]
          (doseq [[k models] (group-by (comp modelsdev/model-key :id) rows)]
            (expect (= {:families (into #{} (filter string?) (map :family models))
                        :release-date (first (sort (keep :release_date models)))}
                       (modelsdev/model-facts (:id (first models))))
                    k))))))

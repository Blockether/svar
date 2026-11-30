(ns com.blockether.svar.internal.modelsdev
  "models.dev catalog loader.

   Reads normalized provider files and model facts generated from
   `resources/models.dev.json` by `make refresh-models`. Router code merges
   these entries with the `KNOWN_PROVIDERS` wire and policy overlay.

   Catalog wins for: pricing, context, modalities, capability flags,
   release dates, family.
   svar overlay wins for: api-style, reasoning-style, llm-headers,
   env-keys, base-url, paths, extra-body, exclude-models, rate budgets,
   default-models.

   Plan-vs-retail pricing — per-provider entries on models.dev already
   reflect plan zeros (e.g. `github-copilot`, `zai-coding-plan` ship
   {input:0, output:0}). For svar's `:openai-codex` and
   `:anthropic-coding-plan` we explicitly want **retail** pricing
   (the user pays at API rates once metered), so the overlay declares
   `:pricing-source` to redirect catalog lookup to the retail provider."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- read-catalog-resource
  [path]
  (let [resource (str "models-dev/" path)]
    (if-let [url (io/resource resource)]
      (with-open [rdr (java.io.PushbackReader. (io/reader url :encoding "UTF-8"))]
        (edn/read rdr))
      (throw (ex-info "Missing bundled model catalog resource" {:resource resource})))))

(def catalog
  "Delayed provider index. Each entry is loaded once, on first use."
  (delay (into {}
               (map (fn [id]
                      [id (delay (read-catalog-resource (str "providers/" (name id) ".edn")))]))
               (read-catalog-resource "providers.edn"))))

(defn- provider-entry
  [provider-id]
  (when-let [entry (get @catalog provider-id)]
    @entry))

(defn normalize-model
  "Translate one models.dev model entry → svar-shaped model metadata.

   Output keys (all optional):
     :name             — canonical wire id (string)
     :display-name     — human label
     :family           — model family slug
     :pricing          — {:input :output :cache-read :cache-write}
     :context          — input + output budget (tokens)
     :input-limit      — input-only cap (when separate)
     :output-limit     — max output tokens
     :reasoning-options — provider-native reasoning controls
     :reasoning?       — reasoning model flag
     :tool-call?       — supports tools
     :attachment?      — supports file/image input
     :temperature?     — temperature param respected
     :open-weights?    — open-weight model
     :modalities       — {:input #{...} :output #{...}}
     :knowledge-cutoff — yyyy-mm string
     :release-date     — yyyy-mm-dd
     :last-updated     — yyyy-mm-dd
     :status           — `alpha`, `beta` or `deprecated` when the provider flags one"
  [m]
  (let [d
        (fn [n]
          (when (some? n) (double n)))

        cost
        (:cost m)

        lim
        (:limit m)

        ;; models.dev writes 0 for a limit that does not apply, as for image models.
        limit
        (fn [n]
          (when (and (integer? n) (pos? (long n))) (long n)))

        modal
        (:modalities m)]

    (cond-> {:name (:id m)}
      (:name m)
      (assoc :display-name (:name m))

      (:family m)
      (assoc :family (:family m))

      cost
      (assoc :pricing
        ;; Coerce to double — models.dev ships ints
        ;; (`5`) where svar code/tests assume floats (`5.0`).
        (cond-> {}
          (some? (:input cost))
          (assoc :input (d (:input cost)))

          (some? (:output cost))
          (assoc :output (d (:output cost)))

          ;; Surface cache_read under both modern
          ;; (`:cache-read`) and svar-legacy (`:cached-input`)
          ;; keys so existing token/estimate-cost paths
          ;; pick it up without an overlay shim.
          (some? (:cache_read cost))
          (assoc :cache-read
            (d (:cache_read cost)) :cached-input
            (d (:cache_read cost)))

          ;; Anthropic ships ONE `cache_write` = the 5-minute
          ;; write rate. Surface it under `:cache-write` AND the
          ;; svar cost-path key `:cache-write-5m` so a slimmed
          ;; overlay need only add the 1h tier (`:cache-write-1h`).
          (some? (:cache_write cost))
          (assoc :cache-write
            (d (:cache_write cost)) :cache-write-5m
            (d (:cache_write cost)))))

      (limit (:context lim))
      (assoc :context (limit (:context lim)))

      (limit (:input lim))
      (assoc :input-limit (limit (:input lim)))

      (limit (:output lim))
      (assoc :output-limit (limit (:output lim)))

      (:reasoning_options m)
      (assoc :reasoning-options
        (mapv #(select-keys % [:type :values :min :max]) (:reasoning_options m)))

      (some? (:reasoning m))
      (assoc :reasoning? (boolean (:reasoning m)))

      (some? (:tool_call m))
      (assoc :tool-call? (boolean (:tool_call m)))

      (some? (:attachment m))
      (assoc :attachment? (boolean (:attachment m)))

      (some? (:temperature m))
      (assoc :temperature? (boolean (:temperature m)))

      (some? (:open_weights m))
      (assoc :open-weights? (boolean (:open_weights m)))

      modal
      (assoc :modalities
        {:input (set (map keyword (:input modal))) :output (set (map keyword (:output modal)))})

      (:knowledge m)
      (assoc :knowledge-cutoff (:knowledge m))

      (:release_date m)
      (assoc :release-date (:release_date m))

      (:last_updated m)
      (assoc :last-updated (:last_updated m))

      (:status m)
      (assoc :status (:status m)))))

(defn provider-models
  "Returns a map of model-name (string) → normalized metadata for
   provider-id, pulled from the models.dev catalog.

   Returns {} when the provider is unknown to models.dev."
  [provider-id]
  (:models (provider-entry provider-id) {}))

(defn model-key
  "Provider-independent lookup key for a model id: lower-cased, without an
   aggregator's `vendor/` prefix, with dotted version separators dashed, so
   `anthropic/claude-opus-4.8` and `claude-opus-4-8` share one key."
  [model-name]
  (let [s
        (str/lower-case (str model-name))

        s
        (subs s (inc (long (or (str/last-index-of s "/") -1))))]

    (str/replace s #"(\d)\.(\d)" "$1-$2")))

(def ^:private model-facts-index
  "`model-key` → `{:families #{...} :release-date ...}` across every provider."
  (delay (read-catalog-resource "model-facts.edn")))

(defn model-facts
  "What the catalog knows about a model id from EVERY provider that lists it:
   `{:families #{family ...} :release-date \"yyyy-mm-dd\"}`, where the date is the
   earliest listing. nil when no provider lists the model."
  [model-name]
  (get @model-facts-index (model-key model-name)))

(defn provider-meta
  "Returns top-level provider info from models.dev:
     {:id :env :api :name :doc :npm}"
  [provider-id]
  (:meta (provider-entry provider-id)))

(defn merge-overlay
  "Merge svar wire/policy overlay onto a models.dev catalog model entry.
   Overlay keys win (api-style, reasoning-style, extra-body, etc).
   Pricing/context/modalities flow from catalog unless overlay overrides."
  [catalog-entry overlay-entry]
  (merge catalog-entry
         overlay-entry
         ;; pricing: deep-merge so an overlay can override one rate without
         ;; nuking the cache-read/cache-write tier from the catalog.
         (when (or (:pricing catalog-entry) (:pricing overlay-entry))
           {:pricing (merge (:pricing catalog-entry) (:pricing overlay-entry))})))

(defn resolve-models
  "Build the final model map for a svar provider id.

   Lookup chain:
     1. catalog provider = (:pricing-source overlay) or provider-id
     2. catalog model map → normalize
     3. overlay (svar-side) wins on api-style/reasoning-style/extra-body
     4. overlay-only entries (not in catalog) pass through unchanged

   `overlay-models` is the per-model map from KNOWN_PROVIDER_MODELS."
  [provider-id overlay-models {:keys [pricing-source]}]
  (let [src
        (or pricing-source provider-id)

        cat-models
        (provider-models src)

        all-names
        (into (set (keys cat-models)) (keys overlay-models))]

    (reduce (fn [acc nm]
              (assoc acc nm (merge-overlay (get cat-models nm) (get overlay-models nm))))
            {}
            all-names)))

(ns semantic-layer.analysis.generate-analysis
  "Master script: regenerate ALL analysis output files from the embedding variants.

  Produces sample_pairs and cluster analysis (v2) for every (model × text-type × catalog ×
  threshold) combination, writing to the structured output directory.

  Run from a dev REPL that has the EE sources on the classpath (so the
  `metabase-enterprise.data-complexity-score.*` code the sibling scripts use resolves — e.g. the
  standard dev setup plus the `:ee` alias). `enterprise/backend/test_resources` is NOT on any deps
  classpath, so the sibling `semantic-layer.analysis.*` namespaces can't be required from the
  classpath — `load-file` them first (that defines their namespaces, which then satisfy this
  script's `:require`), then load this one:
    (load-file \"enterprise/backend/test_resources/semantic_layer/analysis/cluster_analysis_v2.clj\")
    (load-file \"enterprise/backend/test_resources/semantic_layer/analysis/sample_pairs.clj\")
    (load-file \"enterprise/backend/test_resources/semantic_layer/analysis/generate_analysis.clj\")
    (semantic-layer.analysis.generate-analysis/generate-all!
      {:dump-dir \"enterprise/backend/test_resources/semantic_layer/appdb_dump\"})"
  (:require
   [semantic-layer.analysis.cluster-analysis-v2 :as clusters]
   [semantic-layer.analysis.sample-pairs :as sample-pairs]))

(set! *warn-on-reflection* true)

(def ^:private configs
  "All analysis runs to produce. Each entry defines the output subdirectory structure and parameters."
  [;; Arctic-L: names
   {:model "arctic-l" :text "names" :emb-file "names_arctic-l_1024d.json"
    :thresholds [0.80 0.85 0.90 0.95]}
   ;; Arctic-L: names-split
   {:model "arctic-l" :text "names-split" :emb-file "names_split_arctic-l_1024d.json"
    :thresholds [0.80 0.85 0.90 0.95]}
   ;; NOTE: no :search-text variant — generate_embeddings.clj no longer produces a search-text
   ;; embedding file (dropped as dump-unsupported), so running it here would fail on a missing input.

   ;; Arctic-L: typed-split
   {:model "arctic-l" :text "typed-split" :emb-file "typed_split_arctic-l_1024d.json"
    :thresholds [0.80 0.85 0.90 0.95]}
   ;; MiniLM: names-split (lower threshold range)
   {:model "minilm" :text "names-split" :emb-file "names_split_minilm-l6v2_384d.json"
    :thresholds [0.20 0.30 0.40 0.50 0.60 0.70]}
   ;; MiniLM: typed-split (lower threshold range)
   {:model "minilm" :text "typed-split" :emb-file "typed_split_minilm-l6v2_384d.json"
    :thresholds [0.20 0.30 0.40 0.50 0.60 0.70]}])

(defn generate-all!
  "Write the cluster reports and sample pairs for every embedding config and catalog under `dump-dir`."
  [{:keys [dump-dir]}]
  (let [out-base (str dump-dir "/../analysis/output/")]
    (doseq [{:keys [model text emb-file thresholds]} configs
            catalog [:library :universe]]
      (let [dir (str out-base model "/" text "/" (name catalog) "/")]
        (.mkdirs (java.io.File. dir))
        ;; Sample pairs (one per model×text×catalog)
        (println (format "\n=== sample_pairs: %s/%s/%s ===" model text (name catalog)))
        (sample-pairs/run!
         {:dump-dir   dump-dir
          :embeddings emb-file
          :catalog    catalog
          :per-band   100
          :output     (str dir "sample_pairs.edn")})
        ;; Clusters at each threshold
        (doseq [threshold thresholds]
          (let [tag (format "%03d" (int (* threshold 100)))]
            (println (format "\n=== clusters: %s/%s/%s @ %s ===" model text (name catalog) tag))
            (clusters/run!
             {:dump-dir   dump-dir
              :embeddings emb-file
              :catalog    catalog
              :threshold  threshold
              :top-n      15
              ;; HAC only for library at moderate thresholds (small enough + informative)
              :hac?       (and (= catalog :library) (<= (count thresholds) 6))
              :output     (str dir "clusters_v2_" tag ".edn")})))))))

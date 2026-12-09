(ns alida.db.postgres
  (:require [alida.core.attestation :as attestation]
            [alida.core.db :as core-db]
            [alida.core.ledger :as ledger]
            [alida.core.lock :as lock]
            [alida.core.verdict :as verdict]
            [alida.vector.pgvector :as pgvector]
            [clojure.set :as set]
            [clojure.string :as str]
            [next.jdbc :as jdbc])
  (:import [java.sql Timestamp]))

(def ledger-spec
  "The lock namespace must not change: crawls on either side of a deploy would
   otherwise take different locks for the same index."
  {:scope-column "index_name"
   :statuses #{"activated" "complete" "crawling" "created" "embedding" "error" "rejected"
               "superseded" "verifying"}
   :initial-status "created"
   :error-status "error"
   :active-statuses #{"created" "crawling" "embedding" "verifying"}
   :finished-statuses #{"complete" "error"}
   :status-timestamps {"activated" "activated_at"
                       "rejected" "rejected_at"}
   :list-columns ["id" "index_name" "lifecycle_status" "verification_verdict"
                  "embedding_dimensions" "started_at" "finished_at" "activated_at" "rejected_at"]
   :lock-namespace "alida:index:"
   :actor "alida-vector"})

(def default-reuse-candidate-run-limit 5)

(def pruneable-lifecycle-statuses
  #{"complete" "error" "rejected" "superseded"})

(def jdbc-opts
  core-db/jdbc-opts)

(def ^:private pool-options
  {:pool-name "alida-vector"})

(def ^:private migration-dir
  "migrations")

(defn- require-verdict!
  [verdict]
  (let [valid (verdict/valid-verdicts verdict/default-scale)]
    (when-not (contains? valid verdict)
      (throw (ex-info (str "Invalid verification verdict: " verdict)
                      {:verdict verdict
                       :valid valid}))))
  verdict)

(defn datasource
  [database-cfg]
  (core-db/datasource database-cfg pool-options))

(defn migrate!
  [config]
  (core-db/migrate! (:database config) migration-dir pool-options))

(defn rollback-migration!
  [config]
  (core-db/rollback-migration! (:database config) migration-dir pool-options))

(defn- record-event!
  [connectable event]
  (ledger/record-event! connectable ledger-spec (set/rename-keys event {:index_name :scope})))

(defn with-index-lock!
  [connectable index-name f]
  (try
    (ledger/with-scope-lock! connectable ledger-spec index-name f)
    (catch clojure.lang.ExceptionInfo e
      ;; Matching the name leaves a lock failure raised inside f untouched.
      (if (and (lock/locked? e) (= index-name (:lock-name (ex-data e))))
        (throw (ex-info (str "Index is already locked: " index-name)
                        {:type :alida.db.postgres/index-locked
                         :index-name index-name
                         :lock-key (:lock-key (ex-data e))}))
        (throw e)))))

(defn ensure-index!
  [connectable {:keys [name embedding]}]
  (jdbc/execute-one!
   connectable
   ["INSERT INTO alida_indexes (name, embedding_dimensions)
     VALUES (?, ?)
     ON CONFLICT (name) DO UPDATE
     SET embedding_dimensions = EXCLUDED.embedding_dimensions,
         updated_at = now()
     RETURNING *"
    name
    (:embedding_dimensions embedding)]
   jdbc-opts))

(defn create-run!
  ([connectable index-cfg structural-config-hash]
   (create-run! connectable index-cfg structural-config-hash {}))
  ([connectable index-cfg structural-config-hash metadata]
   (jdbc/with-transaction [tx connectable]
     (ensure-index! tx index-cfg)
     (ledger/create-run! tx
                         ledger-spec
                         {:scope (:name index-cfg)
                          :columns {:embedding_dimensions (get-in index-cfg [:embedding :embedding_dimensions])
                                    :structural_config_hash structural-config-hash}
                          :metadata metadata}))))

(defn upsert-source!
  [connectable run source-cfg structural-config-hash {:keys [document_count error_count metadata]}]
  (jdbc/execute-one!
   connectable
   ["INSERT INTO alida_sources
       (run_id, source_id, source_type, structural_config_hash, document_count, error_count, metadata)
     VALUES (?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT (run_id, source_id) DO UPDATE
     SET document_count = EXCLUDED.document_count,
         error_count = EXCLUDED.error_count,
         metadata = EXCLUDED.metadata
     RETURNING *"
    (:id run)
    (:id source-cfg)
    (:type source-cfg)
    structural-config-hash
    (or document_count 0)
    (or error_count 0)
    (core-db/jsonb (or metadata {}))]
   jdbc-opts))

(defn- document-params
  [run source-cfg document]
  [(:id run)
   (:id source-cfg)
   (:external_id document)
   (:canonical_url document)
   (:title document)
   (:locale document)
   (:normalized_content_hash document)
   (:raw_content_hash document)
   (core-db/jsonb {:content_type (:content_type document)
           :html_locale (:html_locale document)
           :language_source (:language_source document)
           :language_confidence (:language_confidence document)})])

(defn insert-document!
  [connectable run source-cfg document]
  (jdbc/execute-one!
   connectable
   (into ["INSERT INTO alida_documents
            (run_id, source_id, external_id, canonical_url, title, locale,
             normalized_content_hash, raw_content_hash, metadata)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
          RETURNING *"]
         (document-params run source-cfg document))
   jdbc-opts))

;; ~7200 docs/insert keeps total bound parameters (9 each) under Postgres' 65535
;; protocol limit with comfortable headroom.
(def ^:private document-insert-batch-size 5000)

(defn insert-documents!
  "Insert all documents for a source in batched multi-row INSERTs (rather than one
   round trip per document) and return the inserted rows in input order. Postgres
   preserves VALUES order in RETURNING, so the rows line up with the input."
  [connectable run source-cfg documents]
  (let [row-placeholder "(?, ?, ?, ?, ?, ?, ?, ?, ?)"]
    (vec
     (mapcat
      (fn [batch]
        (let [sql (str "INSERT INTO alida_documents
                          (run_id, source_id, external_id, canonical_url, title, locale,
                           normalized_content_hash, raw_content_hash, metadata)
                        VALUES "
                       (str/join ", " (repeat (count batch) row-placeholder))
                       " RETURNING *")
              params (mapcat #(document-params run source-cfg %) batch)]
          (jdbc/execute! connectable (into [sql] params) jdbc-opts)))
      (partition-all document-insert-batch-size documents)))))

(defn list-run-documents
  [connectable value]
  (jdbc/execute!
   connectable
   ["SELECT source_id, canonical_url, title, locale, normalized_content_hash, raw_content_hash, metadata
     FROM alida_documents
     WHERE run_id = ?
     ORDER BY source_id, canonical_url"
    (core-db/uuid-value value)]
   jdbc-opts))

(def document-chunk-content-batch-size 500)

(defn list-document-chunk-content
  "Return ordered chunk text for selected documents in a run. Document keys are
   [source-id canonical-url] pairs and are batched to stay below PostgreSQL's
   parameter limit."
  [connectable embedding-dimensions value document-keys]
  (let [table-name (pgvector/dimension-table-name embedding-dimensions)
        document-keys (vec (distinct document-keys))]
    (vec
     (mapcat
      (fn [batch]
        (let [selected-values (str/join ", " (repeat (count batch) "(?, ?)"))
              sql (format
                   "SELECT d.source_id, d.canonical_url, c.chunk_index, c.content
                    FROM (VALUES %s) AS selected(source_id, canonical_url)
                    JOIN alida_documents d
                      ON d.source_id = selected.source_id
                     AND d.canonical_url = selected.canonical_url
                    JOIN %s c ON c.run_id = d.run_id AND c.document_id = d.id
                    WHERE d.run_id = ?
                    ORDER BY d.source_id, d.canonical_url, c.chunk_index"
                   selected-values
                   table-name)
              params (mapcat identity batch)]
          (jdbc/execute! connectable
                         (into [sql] (concat params [(core-db/uuid-value value)]))
                         jdbc-opts)))
      (partition-all document-chunk-content-batch-size document-keys)))))

(defn save-run-diff!
  [connectable value previous-run-id {:keys [summary added_urls removed_urls changed_urls moved_urls
                                             heuristic_security_findings]}]
  (jdbc/execute-one!
   connectable
   ["INSERT INTO alida_run_diffs
       (run_id, previous_run_id, summary, added_urls, removed_urls, changed_urls, moved_urls,
        heuristic_security_findings)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT (run_id) DO UPDATE
     SET previous_run_id = EXCLUDED.previous_run_id,
         summary = EXCLUDED.summary,
         added_urls = EXCLUDED.added_urls,
         removed_urls = EXCLUDED.removed_urls,
         changed_urls = EXCLUDED.changed_urls,
         moved_urls = EXCLUDED.moved_urls,
         heuristic_security_findings = EXCLUDED.heuristic_security_findings,
         created_at = now()
     RETURNING *"
    (core-db/uuid-value value)
    (core-db/uuid-value previous-run-id)
    (core-db/jsonb (or summary {}))
    (core-db/jsonb (or added_urls []))
    (core-db/jsonb (or removed_urls []))
    (core-db/jsonb (or changed_urls []))
    (core-db/jsonb (or moved_urls []))
    (core-db/jsonb (or heuristic_security_findings []))]
   jdbc-opts))

(defn get-run-diff
  [connectable value]
  (jdbc/execute-one!
   connectable
   ["SELECT * FROM alida_run_diffs WHERE run_id = ?" (core-db/uuid-value value)]
   jdbc-opts))

(defn save-deterministic-verification!
  [connectable value {:keys [provider model deterministic_verdict deterministic_findings]}]
  (require-verdict! deterministic_verdict)
  (jdbc/execute-one!
   connectable
   ["INSERT INTO alida_verifications
       (run_id, provider, model, deterministic_verdict, deterministic_findings, raw_response)
     VALUES (?, ?, ?, ?, ?, ?)
     ON CONFLICT (run_id) DO UPDATE
     SET provider = EXCLUDED.provider,
         model = EXCLUDED.model,
         deterministic_verdict = EXCLUDED.deterministic_verdict,
         deterministic_findings = EXCLUDED.deterministic_findings,
         created_at = now()
     RETURNING *"
    (core-db/uuid-value value)
    (or provider "deterministic")
    (or model "deterministic-gate")
    deterministic_verdict
    (core-db/jsonb (or deterministic_findings []))
    (core-db/jsonb {})]
   jdbc-opts))

(defn- vector-literal
  [embedding]
  (if (string? embedding)
    embedding
    (str "[" (str/join "," embedding) "]")))

(defn- search-limit
  [limit]
  (or limit 10))

(defn- timestamp
  [instant]
  (when instant
    (Timestamp/from instant)))

(defn- require-prune-criteria!
  [{:keys [keep-last older-than disabled-embeddings]}]
  (when-not (or (some? keep-last) (some? older-than) disabled-embeddings)
    (throw (ex-info "Prune requires --keep-last, --older-than, or --disabled-embeddings"
                    {:type :alida.db.postgres/prune-requires-criteria})))
  (when (and (some? keep-last) (neg-int? keep-last))
    (throw (ex-info "Prune --keep-last must be zero or greater"
                    {:type :alida.db.postgres/invalid-prune-keep-last
                     :keep-last keep-last}))))

(defn insert-chunks!
  [connectable embedding-dimensions run source-cfg document-row chunks]
  (let [table-name (pgvector/dimension-table-name embedding-dimensions)
        sql (format
             "INSERT INTO %s
                (run_id, source_id, document_id, chunk_index, chunk_count, content_hash, content,
                 embedding, estimated_tokens, heading_path, metadata)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?::vector, ?, ?, ?)"
             table-name)
        param-rows (mapv (fn [{:keys [chunk_index chunk_count content_hash content embedding estimated_tokens heading_path metadata]}]
                           [(:id run)
                            (:id source-cfg)
                            (:id document-row)
                            chunk_index
                            chunk_count
                            content_hash
                            content
                            (vector-literal embedding)
                            estimated_tokens
                            (core-db/jsonb (or heading_path []))
                            (core-db/jsonb (or metadata {}))])
                         chunks)]
    (when (seq param-rows)
      (jdbc/execute-batch! connectable sql param-rows jdbc-opts))))

(defn- droppable-run-partition!
  [connectable embedding-dimensions value]
  (let [partition-name (pgvector/run-partition-name embedding-dimensions value)]
    (jdbc/execute! connectable [(format "DROP TABLE IF EXISTS %s" partition-name)])
    partition-name))

(defn reusable-embeddings
  ([connectable embedding-dimensions index-name embedding-fingerprint content-hashes]
   (reusable-embeddings connectable
                        embedding-dimensions
                        index-name
                        embedding-fingerprint
                        content-hashes
                        {}))
  ([connectable embedding-dimensions index-name embedding-fingerprint content-hashes {:keys [candidate-run-limit]}]
   (let [content-hashes (vec (remove str/blank? (distinct content-hashes)))]
     (if (seq content-hashes)
       (core-db/with-connection
         connectable
         (fn [conn]
           (let [table-name (pgvector/dimension-table-name embedding-dimensions)
                 candidate-run-limit (or candidate-run-limit default-reuse-candidate-run-limit)
                 rows (jdbc/execute!
                       conn
                       [(format
                         "WITH candidate_runs AS (
                           SELECT id, started_at
                           FROM alida_runs
                           WHERE index_name = ?
                             AND embedding_dimensions = ?
                             AND metadata->>'embedding_fingerprint' = ?
                             AND lifecycle_status IN ('complete', 'activated', 'superseded')
                           ORDER BY started_at DESC
                           LIMIT ?
                         )
                         SELECT DISTINCT ON (c.content_hash)
                           c.content_hash,
                           c.embedding::text AS embedding
                         FROM %s c
                         JOIN candidate_runs r ON r.id = c.run_id
                         WHERE c.content_hash = ANY(?)
                         ORDER BY c.content_hash, r.started_at DESC"
                         table-name)
                        index-name
                        embedding-dimensions
                        embedding-fingerprint
                        candidate-run-limit
                        (core-db/text-array conn content-hashes)]
                       jdbc-opts)]
             (into {} (map (juxt :content_hash :embedding)) rows))))
       {}))))

(defn get-run
  [connectable value]
  (jdbc/execute-one!
   connectable
   ["SELECT *,
            metadata->>'embedding_fingerprint' AS embedding_fingerprint,
            metadata->>'embedding_provider' AS embedding_provider,
            COALESCE((metadata->>'embedding_disabled')::boolean, false) AS embedding_disabled
     FROM alida_runs
     WHERE id = ?"
    (core-db/uuid-value value)]
   jdbc-opts))

(defn get-live-run
  [connectable index-name]
  (jdbc/execute-one!
   connectable
   ["SELECT r.*,
            r.metadata->>'embedding_fingerprint' AS embedding_fingerprint,
            r.metadata->>'embedding_provider' AS embedding_provider,
            COALESCE((r.metadata->>'embedding_disabled')::boolean, false) AS embedding_disabled
     FROM alida_indexes i
     JOIN alida_runs r ON r.id = i.live_run_id
     WHERE i.name = ?"
    index-name]
   jdbc-opts))

(defn update-run-status!
  ([connectable value lifecycle-status]
   (update-run-status! connectable value lifecycle-status nil))
  ([connectable value lifecycle-status opts]
   (ledger/update-run-status! connectable ledger-spec value lifecycle-status opts)))

(defn- require-activatable-run!
  [run {:keys [allow-caution?]}]
  (when-not (= "complete" (:lifecycle_status run))
    (throw (ex-info (str "Run is not activatable: " (:id run))
                    {:type :alida.db.postgres/run-not-activatable
                     :run-id (:id run)
                     :lifecycle-status (:lifecycle_status run)
                     :verification-verdict (:verification_verdict run)
                     :reason :not-complete})))
  (when (:embedding_disabled run)
    (throw (ex-info (str "Run was created with disabled embeddings and cannot be activated: " (:id run))
                    {:type :alida.db.postgres/run-not-activatable
                     :run-id (:id run)
                     :lifecycle-status (:lifecycle_status run)
                     :verification-verdict (:verification_verdict run)
                     :reason :embeddings-disabled})))
  (case (:verification_verdict run)
    "pass" nil
    "caution" (when-not allow-caution?
                (throw (ex-info (str "Run is not activatable without allow-caution: " (:id run))
                                {:type :alida.db.postgres/run-not-activatable
                                 :run-id (:id run)
                                 :lifecycle-status (:lifecycle_status run)
                                 :verification-verdict (:verification_verdict run)
                                 :reason :caution-requires-override})))
    nil (throw (ex-info (str "Run is not verified: " (:id run))
                        {:type :alida.db.postgres/run-not-activatable
                         :run-id (:id run)
                         :lifecycle-status (:lifecycle_status run)
                         :verification-verdict nil
                         :reason :not-verified}))
    (throw (ex-info (str "Run is not activatable: " (:id run))
                    {:type :alida.db.postgres/run-not-activatable
                     :run-id (:id run)
                     :lifecycle-status (:lifecycle_status run)
                     :verification-verdict (:verification_verdict run)
                     :reason :verification-not-pass})))
  run)

(defn- run-index-pointer
  [tx value]
  (jdbc/execute-one!
   tx
   ["SELECT name, live_run_id, previous_live_run_id
     FROM alida_indexes
     WHERE live_run_id = ? OR previous_live_run_id = ?
     FOR UPDATE"
    (core-db/uuid-value value)
    (core-db/uuid-value value)]
   jdbc-opts))

(defn list-runs
  ([connectable] (list-runs connectable {}))
  ([connectable {:keys [index_name limit]}]
   (ledger/list-runs connectable ledger-spec {:scope index_name :limit limit})))

(defn save-report!
  [connectable value {:keys [slack_summary full_report]}]
  (jdbc/execute-one!
   connectable
   ["INSERT INTO alida_reports (run_id, slack_summary, full_report)
     VALUES (?, ?, ?)
     ON CONFLICT (run_id) DO UPDATE
     SET slack_summary = EXCLUDED.slack_summary,
         full_report = EXCLUDED.full_report,
         created_at = now()
     RETURNING *"
    (core-db/uuid-value value)
    slack_summary
    full_report]
   jdbc-opts))

(defn get-report
  [connectable value]
  (jdbc/execute-one!
   connectable
   ["SELECT * FROM alida_reports WHERE run_id = ?" (core-db/uuid-value value)]
   jdbc-opts))

(defn- restrict-prune-candidates
  [candidates index-names]
  (let [selected (set index-names)]
    (if (nil? index-names)
      candidates
      (filterv #(contains? selected (:index_name %)) candidates))))

(defn prune-candidate-runs
  [connectable {:keys [keep-last older-than disabled-embeddings index-names]}]
  (require-prune-criteria! {:keep-last keep-last
                            :older-than older-than
                            :disabled-embeddings disabled-embeddings})
  (let [older-than (timestamp older-than)]
    (restrict-prune-candidates
     (core-db/with-connection
       connectable
       (fn [conn]
         (let [index-names-array (when (some? index-names)
                                   (core-db/text-array conn index-names))]
           (jdbc/execute!
            conn
            ["WITH ranked AS (
        SELECT r.*,
               row_number() OVER (
                 PARTITION BY r.index_name
                 ORDER BY r.started_at DESC, r.id DESC
               ) AS index_rank,
               i.live_run_id,
               i.previous_live_run_id
        FROM alida_runs r
        JOIN alida_indexes i ON i.name = r.index_name
      )
      SELECT id, index_name, lifecycle_status, embedding_dimensions, started_at, finished_at
      FROM ranked
      WHERE (?::text[] IS NULL OR index_name = ANY(?::text[]))
        AND id IS DISTINCT FROM live_run_id
        AND id IS DISTINCT FROM previous_live_run_id
        AND lifecycle_status = ANY(?)
        AND (?::integer IS NULL OR index_rank > ?)
        AND (?::timestamptz IS NULL OR started_at < ?)
        AND (?::boolean = false
             OR COALESCE((metadata->>'embedding_disabled')::boolean, false) = true
             OR metadata->>'embedding_provider' = 'noop')
      ORDER BY index_name, started_at"
             index-names-array
             index-names-array
             (core-db/text-array conn pruneable-lifecycle-statuses)
             keep-last
             keep-last
             older-than
             older-than
             (boolean disabled-embeddings)]
            jdbc-opts))))
     index-names)))

(defn- prune-run!
  [tx opts run]
  (let [attestation-reference (jdbc/execute-one!
                               tx
                               ["SELECT verification_input_hash, attestation_attestor
                                 FROM alida_verifications
                                 WHERE run_id = ?
                                   AND verification_input_hash IS NOT NULL
                                   AND attestation_attestor IS NOT NULL"
                                (:id run)]
                               jdbc-opts)
        partition-name (droppable-run-partition!
                        tx
                        (:embedding_dimensions run)
                        (:id run))]
    (jdbc/execute-one! tx
                       ["DELETE FROM alida_runs WHERE id = ?" (:id run)]
                       jdbc-opts)
    (record-event! tx {:index_name (:index_name run)
                       :event_type "run-pruned"
                       :details {:run_id (:id run)
                                 :lifecycle_status (:lifecycle_status run)
                                 :embedding_dimensions (:embedding_dimensions run)
                                 :partition partition-name
                                 :criteria (select-keys opts
                                                        [:keep-last
                                                         :older-than
                                                         :disabled-embeddings
                                                         :index-names])}})
    (cond-> (assoc run :partition partition-name)
      attestation-reference
      (assoc ::attestation-reference attestation-reference))))

(defn- prune-index-runs!
  [connectable opts index-name]
  (with-index-lock!
    connectable
    index-name
    #(jdbc/with-transaction [tx connectable]
       (let [pruned-with-references (->> (prune-candidate-runs tx opts)
                                         (filter (comp #{index-name} :index_name))
                                         (mapv (partial prune-run! tx opts)))
             references (->> pruned-with-references
                             (keep ::attestation-reference)
                             distinct
                             vec)
             pruned-attestation-count
             (attestation/prune-unreferenced-attestations! tx references)]
         {:pruned (mapv (fn [run]
                          (dissoc run ::attestation-reference))
                        pruned-with-references)
          :pruned_attestation_count pruned-attestation-count}))))

(defn prune-runs!
  [connectable opts]
  (require-prune-criteria! opts)
  (let [index-names (->> (prune-candidate-runs connectable opts)
                         (map :index_name)
                         distinct
                         sort
                         vec)
        index-results (mapv (partial prune-index-runs! connectable opts) index-names)
        pruned (into [] (mapcat :pruned) index-results)
        pruned-attestation-count (transduce (map :pruned_attestation_count)
                                             +
                                             0
                                             index-results)]
    {:pruned pruned
     :pruned_count (count pruned)
     :pruned_attestation_count pruned-attestation-count}))

(defn search-live-chunks
  [connectable embedding-dimensions query-embedding {:keys [index_names limit]}]
  (core-db/with-connection
    connectable
    (fn [conn]
      (let [view-name (pgvector/live-view-name embedding-dimensions)
            query-vector (vector-literal query-embedding)
            limit (search-limit limit)]
        (jdbc/execute!
         conn
         (if (seq index_names)
           [(format
             "SELECT index_name, run_id, document_id, source_id, canonical_url, title, locale,
                     content_hash, content, heading_path, metadata, estimated_tokens,
                     (embedding <=> ?::vector) AS distance,
                     (1 - (embedding <=> ?::vector)) AS score
              FROM %s
              WHERE index_name = ANY(?)
              ORDER BY embedding <=> ?::vector
              LIMIT ?"
             view-name)
            query-vector
            query-vector
            (core-db/text-array conn index_names)
            query-vector
            limit]
           [(format
             "SELECT index_name, run_id, document_id, source_id, canonical_url, title, locale,
                     content_hash, content, heading_path, metadata, estimated_tokens,
                     (embedding <=> ?::vector) AS distance,
                     (1 - (embedding <=> ?::vector)) AS score
              FROM %s
              ORDER BY embedding <=> ?::vector
              LIMIT ?"
             view-name)
            query-vector
            query-vector
            query-vector
            limit])
         jdbc-opts)))))

(defn search-run-chunks
  [connectable embedding-dimensions value query-embedding {:keys [limit]}]
  (let [table-name (pgvector/dimension-table-name embedding-dimensions)
        query-vector (vector-literal query-embedding)]
    (jdbc/execute!
     connectable
     [(format
       "SELECT r.index_name, c.run_id, c.document_id, c.source_id, d.canonical_url, d.title,
               d.locale, c.content_hash, c.content, c.heading_path, c.metadata,
               c.estimated_tokens, (c.embedding <=> ?::vector) AS distance,
               (1 - (c.embedding <=> ?::vector)) AS score
        FROM %s c
        JOIN alida_runs r ON r.id = c.run_id
        JOIN alida_documents d ON d.id = c.document_id
        WHERE c.run_id = ?
        ORDER BY c.embedding <=> ?::vector
        LIMIT ?"
       table-name)
      query-vector
      query-vector
      (core-db/uuid-value value)
      query-vector
      (search-limit limit)]
     jdbc-opts)))

(defn activate-run!
  ([connectable value]
   (activate-run! connectable value {}))
  ([connectable value opts]
   (jdbc/with-transaction [tx connectable]
     (let [run (get-run tx value)]
       (when-not run
         (throw (ex-info (str "Unknown run: " value) {:run-id value})))
       (require-activatable-run! run opts)
       (let [index-row (jdbc/execute-one!
                        tx
                        ["SELECT * FROM alida_indexes WHERE name = ? FOR UPDATE" (:index_name run)]
                        jdbc-opts)
             previous-live-id (:live_run_id index-row)]
         (jdbc/execute-one!
          tx
          ["UPDATE alida_indexes
            SET previous_live_run_id = live_run_id,
                live_run_id = ?,
                updated_at = now()
            WHERE name = ?
            RETURNING *"
           (:id run)
           (:index_name run)]
          jdbc-opts)
         (when previous-live-id
           (update-run-status! tx previous-live-id "superseded"))
         (let [activated (update-run-status! tx (:id run) "activated")]
           (record-event! tx {:run_id (:id run)
                              :index_name (:index_name run)
                              :event_type "run-activated"
                              :details {:previous_live_run_id previous-live-id
                                        :allow_caution (:allow-caution? opts)}})
           activated))))))

(defn reject-run!
  [connectable value]
  (jdbc/with-transaction [tx connectable]
    (let [run (get-run tx value)]
      (when-not run
        (throw (ex-info (str "Unknown run: " value) {:run-id value})))
      (when-let [index-row (run-index-pointer tx value)]
        (throw (ex-info (str "Cannot reject run currently referenced by index: " value)
                        {:type :alida.db.postgres/run-is-index-pointer
                         :run-id (:id run)
                         :index-name (:name index-row)
                         :pointer (cond
                                    (= (:id run) (:live_run_id index-row)) :live-run
                                    (= (:id run) (:previous_live_run_id index-row)) :previous-live-run)})))
      (update-run-status! tx value "rejected"))))

(defn rollback-index!
  [connectable index-name]
  (jdbc/with-transaction [tx connectable]
    (let [index-row (jdbc/execute-one!
                     tx
                     ["SELECT * FROM alida_indexes WHERE name = ? FOR UPDATE" index-name]
                     jdbc-opts)]
      (when-not index-row
        (throw (ex-info (str "Unknown index: " index-name) {:index-name index-name})))
      (when-not (:previous_live_run_id index-row)
        (throw (ex-info (str "Index has no previous live run: " index-name)
                        {:index-name index-name})))
      (jdbc/execute-one!
       tx
       ["UPDATE alida_indexes
         SET live_run_id = previous_live_run_id,
             previous_live_run_id = live_run_id,
             updated_at = now()
         WHERE name = ?
         RETURNING *"
        index-name]
       jdbc-opts)
      (update-run-status! tx (:previous_live_run_id index-row) "activated")
      (when (:live_run_id index-row)
        (update-run-status! tx (:live_run_id index-row) "superseded"))
      (record-event! tx {:run_id (:previous_live_run_id index-row)
                         :index_name index-name
                         :event_type "index-rolled-back"
                         :details {:old_live_run_id (:live_run_id index-row)
                                   :new_live_run_id (:previous_live_run_id index-row)}}))))

(defn reconcile-orphaned-runs!
  ([connectable] (reconcile-orphaned-runs! connectable {}))
  ([connectable opts]
   (ledger/reconcile-orphaned-runs! connectable ledger-spec opts)))

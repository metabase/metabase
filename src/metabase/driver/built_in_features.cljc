(ns metabase.driver.built-in-features
  "The features of each driver that the `mbql-compile` tool ([[metabase.query-processor.mbql-compile]]) can compile
  for, as data.

  On the JVM a driver decides what it supports, from its code and from the database it is connected to. The tool has
  neither, so the ClojureScript shim of [[metabase.driver]] reads [[features]]. Each list was made on the JVM, and
  [[metabase.driver.built-in-features-test]] checks there that it is still what the driver says.")

(def features
  "A map from a driver to the set of features that it supports: what
  `(metabase.driver.util/features driver {:lib/type :metadata/database, :id 2147483647, :engine driver})` returns on
  the JVM, for a database with no details and no version, without the `:test/` features that only the test code of a
  driver declares."
  {:sql      #{:advanced-math-expressions
               :basic-aggregations
               :binning
               :case-sensitivity-string-filter-options
               :database-routing
               :date-arithmetics
               :dependencies/native
               :distinct-where
               :expression-aggregations
               :expressions
               :expressions/date
               :expressions/datetime
               :expressions/text
               :expressions/today
               :fingerprint
               :full-join
               :inner-join
               :left-join
               :metadata/key-constraints
               :native-parameter-card-reference
               :native-parameters
               :native-temporal-units
               :nested-queries
               :parameterized-sql
               :parameters/table-reference
               :percentile-aggregations
               :regex
               :regex/lookaheads-and-lookbehinds
               :right-join
               :saved-question-sandboxing
               :schemas
               :standard-deviation-aggregations
               :temporal-extract
               :upload-with-auto-pk
               :window-functions/cumulative
               :window-functions/offset}
   :postgres #{:actions
               :actions/bulk
               :actions/custom
               :actions/data-editing
               :advanced-math-expressions
               :atomic-renames
               :basic-aggregations
               :binning
               :case-sensitivity-string-filter-options
               :connection-impersonation
               :convert-timezone
               :database-replication
               :database-routing
               :date-arithmetics
               :datetime-diff
               :dependencies/native
               :describe-default-expr
               :describe-fields
               :describe-indexes
               :describe-is-generated
               :describe-is-nullable
               :distinct-where
               :expression-aggregations
               :expression-literals
               :expressions
               :expressions/date
               :expressions/datetime
               :expressions/float
               :expressions/integer
               :expressions/text
               :expressions/today
               :fingerprint
               :full-join
               :identifiers-with-spaces
               :index/fetch
               :index/standalone-create
               :inner-join
               :jdbc/set-max-rows
               :jdbc/set-query-timeout
               :jdbc/statements
               :left-join
               :mbql-5-native-query-execution
               :metadata/key-constraints
               :metadata/table-existence-check
               :native-parameter-card-reference
               :native-parameters
               :native-pivot-tables
               :native-temporal-units
               :nested-field-columns
               :nested-queries
               :now
               :parameterized-sql
               :parameters/table-reference
               :percentile-aggregations
               :percentile-aggregations/discrete
               :persist-models
               :regex
               :regex/lookaheads-and-lookbehinds
               :rename
               :right-join
               :saved-question-sandboxing
               :schemas
               :set-timezone
               :split-part
               :stage-ctes
               :stage-ctes/nest-single-row-aggregation
               :standard-deviation-aggregations
               :table-privileges
               :temporal-extract
               :transforms/python
               :transforms/table
               :transforms/testing
               :upload-with-auto-pk
               :uploads
               :uuid-type
               :window-functions/cumulative
               :window-functions/offset
               :workspace}})

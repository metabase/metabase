(ns metabase.query-processor.settings
  "A ClojureScript shim of the JVM namespace `metabase.query-processor.settings`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file.

  The tool has no settings, so each setting here has the value that a Metabase with the default settings has.")

(def absolute-max-results
  "Maximum number of rows the QP should ever return, as on the JVM."
  1048575)

(defn download-row-limit
  "The row limit of a file export. It is not set."
  []
  nil)

(defn attachment-row-limit
  "The row limit of a file attachment. It is not set."
  []
  nil)

(ns ^:synchronized metabase-enterprise.custom-viz-plugin.cache-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.db :as custom-viz-plugin.db]
   [metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin :as custom-viz-plugin]
   [metabase-enterprise.custom-viz-plugin.settings :as custom-viz.settings]
   [metabase-enterprise.custom-viz-plugin.test-util :as cvp.tu]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each
  (fn [thunk]
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       custom-viz-enabled true]
      (thunk))))

;;; ------------------------------------------------ validate-bundle! ------------------------------------------------

(deftest validate-bundle-happy-path-test
  (testing "validate-bundle! returns parsed manifest and a stable sha256"
    (let [bytes (cvp.tu/valid-bundle-bytes "my-viz" {:icon "icon.svg"})
          res   (cache/validate-bundle! bytes)]
      (is (= "my-viz" (get-in res [:manifest :name])))
      (is (= "icon.svg" (get-in res [:manifest :icon])))
      (is (bytes? (:bytes res)))
      (is (string? (:hash res)))
      (is (= 64 (count (:hash res))) "sha256 hex is 64 chars")
      (testing "hash is deterministic"
        (is (= (:hash res) (:hash (cache/validate-bundle! bytes))))))))

(deftest validate-bundle-keeps-only-served-files-test
  (testing "the validated bundle holds only the served files, packed the same however they were archived"
    (let [files (cache/bundle->files (cvp.tu/valid-bundle-bytes "my-viz" {:icon "icon.svg"}))
          res   (cache/validate-bundle! (cvp.tu/make-tgz-bytes (assoc files "dist/index.js.map" (.getBytes "{}" "UTF-8"))))]
      (is (= (set (keys files)) (set (keys (cache/bundle->files (:bytes res))))))
      (is (= (:hash res) (:hash (cache/validate-bundle! (cvp.tu/make-tgz-bytes (reverse files)))))))))

(deftest validate-bundle-captures-version-test
  (testing "metabase.version from the manifest is echoed as :version-str"
    (with-redefs [config/mb-version-info {:tag "v1.60.0"}
                  config/is-dev?         false]
      (let [bytes (cvp.tu/valid-bundle-bytes "ver-viz" {:metabase-version ">=1.60"})
            res   (cache/validate-bundle! bytes)]
        (is (= ">=1.60" (:version-str res)))))))

(deftest validate-bundle-rejects-empty-test
  (testing "empty bytes"
    (is (thrown-with-msg? Exception #"empty"
                          (cache/validate-bundle! (byte-array 0))))))

(deftest validate-bundle-rejects-non-archive-test
  (testing "plain text is not a tar.gz archive"
    (is (thrown-with-msg? Exception #"tar\.gz"
                          (cache/validate-bundle! (.getBytes "not an archive" "UTF-8"))))))

(deftest validate-bundle-requires-manifest-test
  (testing "archive without metabase-plugin.json is rejected"
    (let [bytes (cvp.tu/make-tgz-bytes [["dist/index.js" "console.log('hi')"]])]
      (is (thrown-with-msg? Exception #"metabase-plugin\.json"
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-rejects-entry-paths-an-export-cannot-unpack-test
  (doseq [path ["dist//index.js" "dist/icons/../index.js"]]
    (testing path
      (let [bytes (cvp.tu/make-tgz-bytes [["metabase-plugin.json" (json/encode {:name "my-viz"})]
                                          [path "console.log('hi')"]])]
        (is (thrown-with-msg? Exception #"invalid path"
                              (cache/validate-bundle! bytes)))))))

(deftest validate-bundle-requires-index-js-test
  (testing "archive without dist/index.js is rejected"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" (json/encode {:name "no-bundle"})]])]
      (is (thrown-with-msg? Exception #"index\.js"
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-requires-manifest-name-test
  (testing "manifest without :name is rejected"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" (json/encode {:icon "icon.svg"})]
                  ["dist/index.js" "console.log('hi')"]])]
      (is (thrown-with-msg? Exception #"\"name\""
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-rejects-colon-in-name-test
  (testing "a name containing `:` is rejected, it is the viz-settings key separator"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" (json/encode {:name "a:b"})]
                  ["dist/index.js" "console.log('hi')"]])]
      (is (thrown-with-msg? Exception #"must not contain \":\""
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-accepts-a-non-svg-icon-test
  (testing "a bitmap icon doesn't invalidate a bundle -- an imported plugin keeps working, the icon just isn't served"
    (is (=? {:manifest {:icon "icon.png"}}
            (cache/validate-bundle! (cvp.tu/valid-bundle-bytes "thumbs" {:icon "icon.png"}))))))

(deftest validate-bundle-requires-the-declared-icon-test
  (testing "an SVG icon the manifest declares must be in the archive"
    (doseq [icon ["icon.svg" "./icon.svg"]]
      (testing icon
        (is (thrown-with-msg? Exception #"^dist/assets/icon\.svg not found in bundle$"
                              (cache/validate-bundle!
                               (cvp.tu/make-tgz-bytes
                                [["metabase-plugin.json" (json/encode {:name "thumbs" :icon icon})]
                                 ["dist/index.js" "console.log('hi')"]]))))))))

(deftest check-bundle-icon-test
  (testing "an SVG icon, or none, passes through"
    (doseq [manifest [{:name "thumbs" :icon "icon.svg"} {:name "thumbs"}]]
      (is (= {:manifest manifest} (cache/check-bundle-icon! {:manifest manifest})))))
  (testing "any other icon is a 400"
    (let [e (is (thrown-with-msg? Exception #"Plugin icon \"icon.png\" must be an SVG file"
                                  (cache/check-bundle-icon! {:manifest {:name "thumbs" :icon "icon.png"}})))]
      (is (= 400 (:status-code (ex-data e)))))))

(deftest validate-bundle-accepts-name-that-cannot-name-a-directory-test
  (testing "a name a repository can't use as a directory still validates: registration refuses it, a replacement of a
            plugin registered before the rule does not"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" (json/encode {:name "a b"})]
                  ["dist/index.js" "console.log('hi')"]])]
      (is (= "a b" (get-in (cache/validate-bundle! bytes) [:manifest :name]))))))

(deftest validate-bundle-rejects-invalid-json-manifest-test
  (testing "non-JSON manifest is rejected"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" "not json at all"]
                  ["dist/index.js" "console.log('hi')"]])]
      (is (thrown-with-msg? Exception #"not valid JSON"
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-rejects-tar-bomb-test
  (testing "SECURITY: validate-bundle! rejects archives that expand beyond the uncompressed cap"
    ;; A megabyte of NUL compresses to a few hundred bytes. With a tight cap on
    ;; uncompressed bytes the bomb is refused at extraction time.
    (let [bomb-payload (byte-array (* 32 1024 1024))
          bytes        (cvp.tu/make-tgz-bytes
                        [["metabase-plugin.json" (json/encode {:name "bomb-viz"})]
                         ["dist/index.js" "console.log('hi')"]
                         ["dist/assets/big.bin" bomb-payload]])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"max uncompressed bytes"
                            (cache/validate-bundle! bytes))))))

(deftest validate-bundle-accepts-incompatible-version-test
  (testing "version incompatibilities never fail validation — they surface as soft warnings at read time"
    (with-redefs [config/mb-version-info {:tag "v1.60.0"}
                  config/is-dev?         false]
      (let [bytes (cvp.tu/valid-bundle-bytes "bad-ver" {:metabase-version ">=1.99.0"})
            res   (cache/validate-bundle! bytes)]
        (is (= ">=1.99.0" (:version-str res)))))))

(deftest validate-bundle-rejects-malformed-manifest-test
  (testing "manifest fields with wrong JSON types are rejected with a 400"
    (doseq [opts [{:sdk-version 2}
                  {:metabase-version 1.62}
                  {:icon 5}]]
      (let [bytes (cvp.tu/valid-bundle-bytes "bad-types" opts)
            e     (is (thrown-with-msg? Exception #"metabase-plugin\.json is invalid"
                                        (cache/validate-bundle! bytes))
                      (pr-str opts))]
        (is (= 400 (:status-code (ex-data e))) (pr-str opts)))))
  (testing "a non-string name is rejected before the blank-name check can choke on it"
    (let [bytes (cvp.tu/make-tgz-bytes
                 [["metabase-plugin.json" (json/encode {:name 123})]
                  ["dist/index.js" "console.log('hi')"]])]
      (is (thrown-with-msg? Exception #"metabase-plugin\.json is invalid"
                            (cache/validate-bundle! bytes))))))

;;; ------------------------------------------------ dev-base-url URL validation ------------------------------------------------

(deftest dev-base-url-test
  (testing "accepts http URLs"
    (is (= "http://localhost:5174/" (cache/dev-base-url "http://localhost:5174")))
    (is (= "http://localhost:5174/" (cache/dev-base-url "http://localhost:5174/"))))
  (testing "accepts https URLs to private addresses"
    (is (= "https://192.168.1.50/" (cache/dev-base-url "https://192.168.1.50"))))
  (testing "SECURITY: rejects URLs that resolve to public addresses"
    (is (thrown-with-msg? Exception #"loopback or private"
                          (cache/dev-base-url "https://8.8.8.8"))))
  (testing "SECURITY: rejects link-local address"
    (is (thrown-with-msg? Exception #"loopback or private"
                          (cache/dev-base-url "http://169.254.169.254/latest"))))
  (testing "SECURITY: rejects ftp:// URLs"
    (is (thrown-with-msg? Exception #"http or https"
                          (cache/dev-base-url "ftp://evil.com/bundle"))))
  (testing "SECURITY: rejects jar:// URLs"
    (is (thrown-with-msg? Exception #"http or https"
                          (cache/dev-base-url "jar:file:///app.jar!/secret"))))
  (testing "SECURITY: rejects URLs with no scheme"
    (is (thrown? Exception
                 (cache/dev-base-url "localhost:5174"))))
  (testing "SECURITY: rejects file:// URLs"
    (is (thrown-with-msg? Exception #"http or https"
                          (cache/dev-base-url "file:///etc/passwd")))))

(deftest fetch-dev-manifest-test
  (testing "returns a well-formed manifest"
    (with-redefs [http/get (constantly {:headers {:content-type "application/json"}
                                        :body    (json/encode {:name "dev-viz"})})]
      (is (= {:name "dev-viz"}
             (cache/fetch-dev-manifest "http://localhost:5174")))))
  (testing "returns nil when the manifest cannot be fetched"
    (with-redefs [http/get (fn [& _] (throw (Exception. "connection refused")))]
      (is (nil? (cache/fetch-dev-manifest "http://localhost:5174")))))
  (testing "rejects a structurally invalid manifest, same as the upload path"
    (with-redefs [http/get (constantly {:headers {:content-type "application/json"}
                                        :body    (json/encode {:name 123})})]
      (is (thrown-with-msg? Exception #"is invalid"
                            (cache/fetch-dev-manifest "http://localhost:5174")))))
  (testing "rejects a non-SVG icon while developing, same as the upload path"
    (with-redefs [http/get (constantly {:headers {:content-type "application/json"}
                                        :body    (json/encode {:name "dev-viz" :icon "icon.png"})})]
      (let [e (is (thrown-with-msg? Exception #"Plugin icon \"icon.png\" must be an SVG file"
                                    (cache/fetch-dev-manifest "http://localhost:5174")))]
        (is (= 400 (:status-code (ex-data e))))))))

(deftest dev-fetch-surfaces-validation-errors-test
  (testing "a URL that fails validation surfaces as a 400, not as a silently-down dev server --
            DNS can change between saving the URL and fetching from it"
    (with-redefs [http/get (fn [& _] (throw (Exception. "should not be reached")))]
      (doseq [[url pattern] [["https://8.8.8.8" #"loopback or private"]
                             ["file:///etc/passwd" #"http or https"]]]
        (let [e (is (thrown-with-msg? Exception pattern (cache/fetch-dev-bundle url)))]
          (is (= 400 (:status-code (ex-data e)))))
        (let [e (is (thrown-with-msg? Exception pattern (cache/fetch-dev-manifest url)))]
          (is (= 400 (:status-code (ex-data e)))))
        (let [e (is (thrown-with-msg? Exception pattern (cache/fetch-dev-asset url "icon.svg")))]
          (is (= 400 (:status-code (ex-data e)))))))))

(deftest dev-fetch-requires-the-dev-servers-content-type-test
  (testing "a response that isn't what the dev server would have served is refused, not parsed --
            a dev URL may still be pointed at an internal service, and this bounds what it can hand back"
    (doseq [[what ctype body] [["an internal admin page" "text/html" "<html>secrets</html>"]
                               ["a response with no content type" nil "{\"name\":\"x\"}"]]]
      (testing what
        (with-redefs [http/get (constantly {:headers (when ctype {:content-type ctype})
                                            :body    body})]
          (is (thrown-with-msg? Exception #"Dev bundle URL returned"
                                (cache/fetch-dev-manifest "http://localhost:5174")))
          (is (thrown-with-msg? Exception #"Dev bundle URL returned"
                                (cache/fetch-dev-bundle "http://localhost:5174")))))))
  (testing "the content types the CLI's own dev server serves are accepted"
    (with-redefs [http/get (constantly {:headers {:content-type "application/javascript; charset=utf-8"}
                                        :body    "export default {}"})]
      (is (= "export default {}" (:content (cache/fetch-dev-bundle "http://localhost:5174")))
          "a charset parameter on the header is stripped before comparison"))))

(deftest set-or-clear-dev-bundle!-test
  (mt/with-premium-features #{:custom-viz}
    (mt/with-temp [:model/CustomVizPlugin {id :id} {:identifier   "test-viz"
                                                    :display_name "test-viz"
                                                    :status       :active}]
      (testing "sets a valid http URL"
        (custom-viz-plugin/set-or-clear-dev-bundle! id "http://localhost:5174")
        (is (= "http://localhost:5174"
               (t2/select-one-fn :dev_bundle_url :model/CustomVizPlugin :id id))))
      (testing "clears the URL with nil"
        (custom-viz-plugin/set-or-clear-dev-bundle! id nil)
        (is (nil? (t2/select-one-fn :dev_bundle_url :model/CustomVizPlugin :id id))))
      (testing "clears the URL with empty string"
        (custom-viz-plugin/set-or-clear-dev-bundle! id "http://localhost:5174")
        (custom-viz-plugin/set-or-clear-dev-bundle! id "")
        (is (nil? (t2/select-one-fn :dev_bundle_url :model/CustomVizPlugin :id id))))
      (testing "SECURITY: rejects file:// URLs"
        (is (thrown-with-msg? Exception #"http or https"
                              (custom-viz-plugin/set-or-clear-dev-bundle! id "file:///etc/passwd")))))))

;;; ------------------------------------------------ Asset Whitelist ------------------------------------------------

(deftest resolve-asset-whitelist-test
  (testing "SECURITY: resolve-asset only serves the manifest icon"
    (mt/with-premium-features #{:custom-viz}
      (let [manifest {:name "test-viz"
                      :icon "icon.svg"}]
        (mt/with-temp [:model/CustomVizPlugin plugin {:identifier   "test-viz"
                                                      :display_name "test-viz"
                                                      :status       :active
                                                      :bundle_hash  "abc123"
                                                      :manifest     manifest}]
          (mt/with-dynamic-fn-redefs [cache/get-asset (fn [_ asset-name] (.getBytes (str "bytes:" asset-name) "UTF-8"))]
            (testing "serves the manifest icon"
              (is (= "bytes:icon.svg"
                     (some-> (cache/resolve-asset plugin "icon.svg") (String. "UTF-8")))))
            (testing "returns nil for any asset other than the icon"
              (is (nil? (cache/resolve-asset plugin "thumb.png")))
              (is (nil? (cache/resolve-asset plugin "not-listed.png"))))
            (testing "returns nil for path traversal attempts"
              (is (nil? (cache/resolve-asset plugin "../../../etc/passwd"))))
            (testing "returns nil for absolute path attempts"
              (is (nil? (cache/resolve-asset plugin "/etc/passwd"))))))))))

;;; ------------------------------------------------ insert-bundle!/save-bundle! state consistency ------------------------------------------------

(deftest insert-bundle-test
  (testing "insert-bundle! creates an :active row with derived fields from the manifest"
    (mt/with-premium-features #{:custom-viz}
      (mt/with-model-cleanup [:model/CustomVizPlugin]
        (let [validated (cache/validate-bundle! (cvp.tu/valid-bundle-bytes "new-viz" {:icon "icon.svg"}))
              row       (custom-viz-plugin/insert-bundle! "new-viz" validated)]
          (is (some? (:id row)))
          (is (= :active (:status row)))
          (is (= "new-viz" (:identifier row)))
          (is (= "new-viz" (:display_name row)))
          (is (= "icon.svg" (:icon row)))
          (is (= (:hash validated) (:bundle_hash row))
              "bundle_hash matches the validated sha256"))))))

(deftest save-bundle-test
  (testing "save-bundle! replaces an existing row's derived fields"
    (mt/with-premium-features #{:custom-viz}
      (mt/with-temp [:model/CustomVizPlugin {id :id} {:identifier    "save-viz"
                                                      :display_name  "old"
                                                      :status        :error
                                                      :error_message "something"
                                                      :bundle        (.getBytes "old" "UTF-8")
                                                      :bundle_hash   "oldhash"}]
        (let [validated (cache/validate-bundle! (cvp.tu/valid-bundle-bytes "save-viz" {:icon "new.svg"}))
              row       (custom-viz-plugin/save-bundle! {:id id} validated)]
          (is (= :active (:status row))
              "plugin should be active after a successful save")
          (is (nil? (:error_message row))
              "error_message should be cleared")
          (is (= "new.svg" (:icon row)))
          (is (= (:hash validated) (:bundle_hash row)))
          (is (not= "oldhash" (:bundle_hash row))))))))

;;; ------------------------------------------------ integrity check on serve ------------------------------------------------

(deftest get-bundle-rejects-mismatched-hash-test
  (testing "SECURITY: get-bundle refuses to serve when stored bytes don't match bundle_hash"
    (mt/with-premium-features #{:custom-viz}
      (mt/with-temp [:model/CustomVizPlugin plugin {:identifier   "tampered-viz"
                                                    :display_name "tampered-viz"
                                                    :status       :active
                                                    :bundle       (cvp.tu/valid-bundle-bytes "tampered-viz")}]
        (t2/update! (t2/table-name :model/CustomVizPlugin) :id (:id plugin) {:bundle_hash "deadbeef"})
        (is (nil? (cache/get-bundle (assoc plugin :bundle_hash "deadbeef")))
            "mismatch between bundle bytes and bundle_hash must not be served")))))

;;; ------------------------------------------------ resolve-bundle precedence ------------------------------------------------

(deftest resolve-bundle-dev-url-takes-precedence-test
  (testing "resolve-bundle prefers dev URL over the uploaded bundle when both are present"
    (mt/with-premium-features #{:custom-viz}
      (mt/with-dynamic-fn-redefs [custom-viz.settings/custom-viz-plugin-dev-mode-enabled (constantly true)]
        (mt/with-temp [:model/CustomVizPlugin {id :id} {:identifier     "precedence"
                                                        :display_name   "precedence"
                                                        :status         :active
                                                        :bundle_hash    "abc123"
                                                        :dev_bundle_url "http://localhost:5174"}]
          (let [dev-called? (atom false)
                fs-called?  (atom false)]
            (mt/with-dynamic-fn-redefs [cache/fetch-dev-bundle (fn [_] (reset! dev-called? true) {:content "dev-js" :hash "d1"})
                                        cache/get-bundle      (fn [_] (reset! fs-called? true) {:content "fs-js" :hash "g1"})]
              (let [result (cache/resolve-bundle {:id id})]
                (is (true? @dev-called?) "dev bundle fetch should be called")
                (is (false? @fs-called?) "filesystem bundle should not be called when dev URL is set")
                (is (= "dev-js" (:content result)))))))))))

(deftest check-new-identifiers-free-test
  (testing "an identifier listed twice isn't reported as differing in case from itself"
    (mt/with-dynamic-fn-redefs [custom-viz-plugin.db/plugin-identifiers-ignoring-case (constantly [])]
      (is (nil? (cache/check-new-identifiers-free! ["thumbs" "thumbs"])))))
  (testing "an existing plugin the app DB matches more loosely than case is named without a missing identifier"
    (mt/with-dynamic-fn-redefs [custom-viz-plugin.db/plugin-identifiers-ignoring-case (constantly ["thumbs"])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"^A new custom viz plugin identifier can't be told apart from the existing plugin \"thumbs\"$"
                            (cache/check-new-identifiers-free! ["thumbs "]))))))

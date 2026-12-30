(ns metabase.channel.render.image-bundle-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.render.image-bundle :as image-bundle]
   [metabase.channel.shared :as channel.shared]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- image-file-name!
  "The name of the file that [[image-bundle/image-url!]] writes for some PNG bytes."
  []
  (let [dir (channel.shared/attachment-dir)]
    (try
      (.getName (io/as-file (image-bundle/image-url! dir (byte-array [1 2 3]))))
      (finally
        (channel.shared/delete-attachment-dir! dir)))))

(deftest attachment-image-file-name-test
  (testing "Filename prefixes generated for attachments for EE with whitelabel feature flag uses the application name as the prefix"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:whitelabel}
       (mt/with-temporary-setting-values [application-name "Zorptech Blimwix"]
         (is (str/starts-with? (image-file-name!) "zorptech_blimwix_channel_image_"))))))
  (testing "Filename prefixes generated for attachments for OSS or EE-without-whitelabel feature flag defaults to Metabase as the prefix"
    (is (str/starts-with? (image-file-name!) "metabase_channel_image_")))
  (testing "Special characters in the application name are slugified into underscores rather than leaking into the filename"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:whitelabel}
       (mt/with-temporary-setting-values [application-name "Zog & Blerp's!"]
         (is (str/starts-with? (image-file-name!) "zog___blerp_s__channel_image_")))))))

(ns metabase.channel.template.handlebars-helper-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.template.handlebars :as handlebars]
   [metabase.channel.template.handlebars-helper :as handlebars-helper]
   [metabase.test :as mt]
   [metabase.util :as u]))

;; TODO (Cam 2026-12-11) this is used but Kondo reports zero usages... I can't figure out why tho because the hook
;; in [[hooks.metabase.channel.template.handlebars-helper]] looks correct. Investigate further.
(handlebars-helper/defhelper
  format-name
  "Format a name with title and uppercase options."
  [name _params {:keys [title uppercase] :or {title "Mr."}} _options]
  (if uppercase
    (str title (u/upper-case-en name))
    (str title name)))

(deftest helper-with-keyword-params-test
  (let [hbs (handlebars/registry (handlebars/default-loader))]
    (handlebars-helper/register-helper hbs "format-name" format-name)
    (is (= "Mr.Romeo" (handlebars/render-string hbs "{{format-name name}}" {:name "Romeo"})))
    (is (= "Ms.JULIET" (handlebars/render-string hbs "{{format-name name title=\"Ms.\" uppercase=true}}" {:name "Juliet"})))))

(handlebars-helper/defhelper
  ifequals
  "ifequals"
  [x [y] _kparams options]
  (if (= x y)
    (handlebars-helper/option-block-body options)
    (handlebars-helper/option-else-block options)))

(deftest block-body-test
  (let [hbs (handlebars/registry (handlebars/default-loader))
        hot-dog-not-hot-dog #(handlebars/render-string hbs "{{#ifequals food \"Hot Dog\"}}It's a Hot Dog{{else}}Not Hot Dog{{/ifequals}}" {:food %})]
    (handlebars-helper/register-helper hbs "ifequals" ifequals)
    (is (= "It's a Hot Dog" (hot-dog-not-hot-dog "Hot Dog")))
    (is (= "Not Hot Dog" (hot-dog-not-hot-dog "Pho")))))

;; predefined helper tests
(deftest equals-test
  (let [hot-dog-not-hot-dog #(handlebars/render-string "{{#if (equals product.name \"Hot Dog\")}}Hot Dog{{else}}Not Hot Dog{{/if}}" {:product %})]
    (is (= "Hot Dog" (hot-dog-not-hot-dog {:name "Hot Dog"})))
    (is (= "Not Hot Dog" (hot-dog-not-hot-dog {:name "Pho"})))))

(deftest format-date-test
  (let [format-date #(handlebars/render-string "{{format-date date 'dd-MM-YY'}}" {:date %})]
    (testing "argument can be a string"
      (is (= "30-01-00" (format-date "2000-01-30"))))
    (testing "argument can be a datetime object"
      (is (= "30-01-00" (format-date (t/instant "2000-01-30T00:00:00Z")))))))

(deftest mailto-url-test
  (let [mailto-url #(handlebars/render-string "{{{mailto-url email}}}" {:email %})]
    (testing "ordinary addresses are unchanged"
      (is (= "mailto:first.last+tag@corp.com" (mailto-url "first.last+tag@corp.com"))))
    (testing "only `%`, `?` and `#` are percent-encoded"
      (is (= "mailto:a%25b%3Fcc=c%23d&e@corp.com" (mailto-url "a%b?cc=c#d&e@corp.com"))))))

(deftest now-test
  (mt/with-clock #t "2019-12-10T00:00-08:00[US/Pacific]"
    (is (= "2019-12-10T08:00:00Z" (handlebars/render-string "{{now}}" {})))))

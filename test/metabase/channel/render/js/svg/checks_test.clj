(ns metabase.channel.render.js.svg.checks-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.render.js.svg.checks :as svg.checks])
  (:import
   (java.awt Color)
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream ByteArrayOutputStream)
   (java.nio.charset StandardCharsets)
   (java.util Base64)
   (javax.imageio ImageIO)
   (org.apache.batik.anim.dom SAXSVGDocumentFactory SVGOMDocument)))

(set! *warn-on-reflection* true)

(defn- parse-svg
  ^SVGOMDocument [^String s]
  (with-open [is (ByteArrayInputStream. (.getBytes s StandardCharsets/UTF_8))]
    (.createDocument (SAXSVGDocumentFactory. "org.apache.xerces.parsers.SAXParser") nil is)))

(deftest refuse-doctype!-test
  (testing "an svg declaring a DOCTYPE or entities is refused before parsing"
    (doseq [svg [(str "<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY a \"aaaa\">]>"
                      "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"><text>&a;</text></svg>")
                 (str "<!doctype svg><svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must not declare a DOCTYPE"
                            (svg.checks/refuse-doctype! svg))))))

(defn- solid-png-bytes
  "PNG bytes of a 2x2 image filled with `color`."
  ^bytes [^Color color]
  (let [image (BufferedImage. 2 2 BufferedImage/TYPE_INT_RGB)]
    (doseq [x (range 2)
            y (range 2)]
      (.setRGB image x y (.getRGB color)))
    (with-open [os (ByteArrayOutputStream.)]
      (ImageIO/write image "png" os)
      (.toByteArray os))))

(defn- data-uri-svg
  "An svg embedding `data-uri` as a 10x10 `<image>`, via the `xlink:href` or plain `href` attribute."
  [data-uri attr]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
       "<image " attr "=\"" data-uri "\" x=\"0\" y=\"0\" width=\"10\" height=\"10\"/></svg>"))

(defn- png-data-uri
  "A `data:` URI for a `side` x `side` all-black 1-bit PNG: tiny compressed, `side`^2 pixels decoded."
  [side]
  (let [image (BufferedImage. side side BufferedImage/TYPE_BYTE_BINARY)]
    (with-open [os (ByteArrayOutputStream.)]
      (ImageIO/write image "png" os)
      (str "data:image/png;base64," (.encodeToString (Base64/getEncoder) (.toByteArray os))))))

(defn- check-embedded-resources! [svg]
  (svg.checks/check-embedded-resources! (parse-svg svg)))

(deftest check-embedded-resources!-test
  (testing "an embedded image that would decode past the pixel budget is refused before Batik decodes it (a
            compressed image inside the result-string cap can otherwise demand hundreds of MB of host heap)"
    (doseq [attr ["xlink:href" "href"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Embedded images would decode to"
                            (check-embedded-resources! (data-uri-svg (png-data-uri 8000) attr)))
          attr)))
  (let [nested (str "data:image/svg+xml;base64,"
                    (.encodeToString (Base64/getEncoder)
                                     (.getBytes (str "<!DOCTYPE svg [<!ENTITY c \"green\">]>"
                                                     "<svg xmlns=\"http://www.w3.org/2000/svg\">"
                                                     "<rect id=\"r\" width=\"10\" height=\"10\" fill=\"&c;\"/>"
                                                     "<linearGradient id=\"g\"/></svg>")
                                                "UTF-8")))]
    (testing "an embedded image Batik can't load (a nested svg, a GIF, a PNG under another media type) is refused
              before the render, naming the formats it accepts"
      (let [gif-bytes (with-open [os (ByteArrayOutputStream.)]
                        (ImageIO/write (BufferedImage. 2 2 BufferedImage/TYPE_INT_RGB) "gif" os)
                        (.toByteArray os))
            png-bytes (solid-png-bytes Color/GREEN)
            base64    #(.encodeToString (Base64/getEncoder) ^bytes %)]
        (doseq [data-uri [nested
                          (str "data:image/gif;base64," (base64 gif-bytes))
                          (str "data:image/png;base64," (base64 gif-bytes))
                          (str "data:image/gif;base64," (base64 png-bytes))]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be base64 PNG or JPEG"
                                (check-embedded-resources! (data-uri-svg data-uri "xlink:href")))
              (subs data-uri 0 20)))))
    (testing "a data: URI on any other element is refused — Batik would load a nested svg document (and its
              DOCTYPE) through its own loader, bypassing the outer DOCTYPE check"
      (doseq [inner [(str "<use xlink:href=\"" nested "#r\"/>")
                     (str "<linearGradient id=\"lg\" xlink:href=\"" nested "#g\"/>"
                          "<rect width=\"10\" height=\"10\" fill=\"url(#lg)\"/>")]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only image elements may embed data: URIs"
                              (check-embedded-resources!
                               (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
                                    inner "</svg>"))))))
    (testing "a CSS url() reference to a data: URI is refused too — Batik resolves fill/style/filter/mask/clip-path
              references through the same loader"
      (doseq [attr ["fill" "filter" "mask" "clip-path"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"url\(\) references must be local"
                              (check-embedded-resources!
                               (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                    "<rect width=\"10\" height=\"10\" " attr "=\"url(" nested "#g)\"/></svg>")))
            attr))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"url\(\) references must be local"
                            (check-embedded-resources!
                             (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                  "<rect width=\"10\" height=\"10\" style=\"fill: url( '" nested "#g' )\"/></svg>")))
          "inline style, with the quoting and spacing CSS allows")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CSS escapes are not allowed"
                            (check-embedded-resources!
                             (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                  "<rect width=\"10\" height=\"10\" fill=\"\\75 rl(#x)\"/></svg>")))
          "a CSS escape that could spell url( past the scan"))
    (testing "a local url(#id) reference — how charts use gradients and clip paths — passes"
      (is (nil? (check-embedded-resources!
                 (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                      "<linearGradient id=\"lg\"><stop offset=\"0\" stop-color=\"red\"/></linearGradient>"
                      "<rect width=\"10\" height=\"10\" fill=\"url(#lg)\" style=\"stroke: url( #lg )\"/></svg>"))))))
  (testing "a small embedded image within the budget passes"
    (is (nil? (check-embedded-resources! (data-uri-svg (png-data-uri 64) "xlink:href"))))))

(defn- nested-use-svg
  "An svg whose `depth` levels each `<use>` the level below twice, so it expands to ~2^depth elements."
  [depth]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
       "<defs><rect id=\"a0\" width=\"1\" height=\"1\"/>"
       (apply str (for [i (range 1 depth)]
                    (format "<g id=\"a%d\"><use xlink:href=\"#a%d\"/><use xlink:href=\"#a%d\"/></g>" i (dec i) (dec i))))
       (format "</defs><use xlink:href=\"#a%d\"/></svg>" (dec depth))))

(deftest check-expanded-size!-test
  (testing "an svg whose nested <use>s expand past the element budget is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                          (svg.checks/check-expanded-size! (parse-svg (nested-use-svg 30))))))
  (testing "modest <use> nesting passes"
    (is (pos-int? (svg.checks/check-expanded-size! (parse-svg (nested-use-svg 8)))))))

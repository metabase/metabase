(ns metabase.channel.render.js.svg-test
  "Testing of the svgs produced by the graal js engine and the static-viz bundle. The model is

  query-results -> js engine with bundle -> svg-string -> svg png renderer

  the svg png renderer does not understand nested html elements so we ensure that there are no divs, spans, etc in the
  resulting svg."
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.channel.render.js.svg :as js.svg]
   [metabase.channel.render.js.svg.checks :as svg.checks]
   [metabase.test :as mt])
  (:import
   (java.awt Color)
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream ByteArrayOutputStream File)
   (java.util Base64)
   (javax.imageio ImageIO)
   (org.apache.batik.anim.dom SVGOMDocument)
   (org.apache.batik.transcoder TranscoderException)
   (org.apache.batik.transcoder.image PNGTranscoder)
   (org.w3c.dom Element Node)))

(set! *warn-on-reflection* true)

(use-fixtures :each
  (fn warn-possible-rebuild
    [thunk]
    (testing "[PRO TIP] If this test fails, you may need to rebuild the bundle with `bun run build-static-viz`\n"
      (thunk))))

(def ^:private parse-svg #'js.svg/parse-svg-string)

(deftest ^:parallel post-process-test
  (let [svg   "<svg xmlns=\"http://www.w3.org/2000/svg\"><g><line/></g><g><rect/></g><g><circle/></g></svg>"
        nodes (atom [])]
    (#'js.svg/post-process (parse-svg svg)
                           (fn [^Node node] (swap! nodes conj (.getNodeName node))))
    (is (= ["svg" "g" "line" "g" "rect" "g" "circle"] @nodes))))

(deftest ^:parallel fix-fill-test
  (let [svg "<svg xmlns=\"http://www.w3.org/2000/svg\"><line x1=\"0\" y1=\"260\" x2=\"540\" y2=\"260\" fill=\"transparent\"></line></svg>"

        ^SVGOMDocument document (parse-svg svg)
        ^Element line           (..  document
                                     (getDocumentElement)
                                     (getChildNodes)
                                     (item 0))]
    (is (.hasAttribute line "fill"))
    (is (= "transparent"
           (.getAttribute line "fill")))
    ;; unfortunately these objects are mutable. It does return the line but want to emphasize that is works by
    ;; mutation
    (#'js.svg/fix-fill line)
    (is (not (.hasAttribute line "fill")))
    (is (.hasAttribute line "fill-opacity"))
    (is (= "0.0"
           (.getAttribute line "fill-opacity")))))

(deftest ^:parallel clear-style-node-test
  (testing "a <style> is emptied whatever prefix binds it to the svg namespace"
    (doseq [svg ["<svg xmlns=\"http://www.w3.org/2000/svg\"><style>rect{fill:red}</style></svg>"
                 (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:svg=\"http://www.w3.org/2000/svg\">"
                      "<svg:style>rect{fill:red}</svg:style></svg>")]]
      (let [^SVGOMDocument document (parse-svg svg)
            ^Element style          (.. document (getDocumentElement) (getFirstChild))]
        (#'js.svg/clear-style-node style)
        (is (= "" (.getTextContent style)) svg)))))

(deftest ^:parallel icon-svg-string-escapes-color-test
  (testing "a color full of xml metacharacters cannot inject markup into the icon svg (SEC-722)"
    (let [payload                 (str "red\"/><image xmlns:xlink=\"http://www.w3.org/1999/xlink\" "
                                       "xlink:href=\"file:///etc/passwd\" width=\"33\" height=\"33\"/><path d=\"")
          ^SVGOMDocument document (parse-svg (#'js.svg/icon-svg-string :bell payload))
          ^Element path           (.. document (getDocumentElement) (getChildNodes) (item 0))
          nodes                   (atom [])]
      (#'js.svg/post-process document (fn [^Node node] (swap! nodes conj (.getNodeName node))))
      (is (= ["svg" "path"] @nodes)
          "the payload must not add any elements to the document")
      (is (= payload (.getAttribute path "fill"))
          "the color survives escaping as a plain attribute value"))))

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

(defn- image-svg
  "An svg whose entire canvas is an `<image>` pointing at `href`."
  [href]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
       "<image xlink:href=\"" href "\" x=\"0\" y=\"0\" width=\"10\" height=\"10\"/></svg>"))

(defn- render-center-pixel
  "Rasterize `svg-string` and return the `[r g b]` of the center pixel, or `::blocked` if Batik refused to render it."
  [svg-string]
  (binding [js.svg/*chart-size* {:width 20 :height 20}]
    (try
      (let [image (ImageIO/read (ByteArrayInputStream. (js.svg/svg-string->bytes svg-string)))
            argb  (.getRGB image (quot (.getWidth image) 2) (quot (.getHeight image) 2))]
        [(bit-and (bit-shift-right argb 16) 0xFF)
         (bit-and (bit-shift-right argb 8) 0xFF)
         (bit-and argb 0xFF)])
      (catch TranscoderException _ ::blocked))))

(deftest ^:parallel svg-string->bytes-refuses-external-resources-test
  (testing "an svg may not pull in a resource from outside the document (SEC-722)"
    (let [secret (doto ^File (File/createTempFile "metabase-svg-test" ".png") (.deleteOnExit))]
      (io/copy (solid-png-bytes Color/RED) secret)
      (is (= ::blocked (render-center-pixel (image-svg (str "file://" (.getAbsolutePath secret)))))
          "a file: reference must not be read off the server's disk and rasterized into the output"))
    (is (= ::blocked (render-center-pixel (image-svg "https://example.com/x.png")))
        "nor may an absolute http(s) reference be fetched server-side"))
  (testing "images embedded in the document itself still render"
    (let [data-uri (str "data:image/png;base64,"
                        (.encodeToString (Base64/getEncoder) (solid-png-bytes Color/GREEN)))]
      (is (= [0 255 0] (render-center-pixel (image-svg data-uri)))))))

(def ^:private nested-svg-data-uri
  "A nested svg whose pattern `#p` paints lime only by expanding its DOCTYPE entity."
  (str "data:image/svg+xml;base64,"
       (.encodeToString (Base64/getEncoder)
                        (.getBytes (str "<!DOCTYPE svg [<!ENTITY c \"lime\">]>"
                                        "<svg xmlns=\"http://www.w3.org/2000/svg\">"
                                        "<pattern id=\"p\" width=\"10\" height=\"10\" patternUnits=\"userSpaceOnUse\">"
                                        "<rect width=\"10\" height=\"10\" fill=\"&c;\"/></pattern></svg>")
                                   "UTF-8"))))

(deftest svg-string->bytes-refuses-nested-svg-documents-test
  (testing "a stylesheet bound to the svg namespace by a prefix cannot pull in a nested svg"
    (is (not= [0 255 0]
              (render-center-pixel
               (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:svg=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                    "<svg:style>rect{fill:url(" nested-svg-data-uri "#p)}</svg:style>"
                    "<rect width=\"10\" height=\"10\"/></svg>")))))
  (testing "Batik itself refuses to load anything but an embedded raster, even where the markup checks miss a reference"
    (mt/with-dynamic-fn-redefs [svg.checks/check-embedded-resources! (constantly nil)]
      (is (= ::blocked
             (render-center-pixel
              (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                   "<rect width=\"10\" height=\"10\" fill=\"url(" nested-svg-data-uri "#p)\"/></svg>"))))
      (is (= ::blocked (render-center-pixel (image-svg "data:image/png;charset=x;base64,AAAA")))
          "the media type must match exactly")
      (doseq [^String media-type ["png" "jpeg"]]
        (with-open [os (ByteArrayOutputStream.)]
          (ImageIO/write (BufferedImage. 2 2 BufferedImage/TYPE_INT_RGB) media-type os)
          (is (vector? (render-center-pixel (image-svg (str "data:image/" media-type ";base64,"
                                                            (.encodeToString (Base64/getEncoder) (.toByteArray os))))))
              (str media-type " still renders")))))))

(deftest svg-string->bytes-clamps-aspect-ratio-height-test
  (testing "when the raster height follows the svg's aspect ratio (email/Slack: no explicit chart size), it is
            capped — an untrusted custom-viz svg with an extreme aspect ratio must not size a host-heap raster"
    (let [svg   (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"1000\">"
                     "<rect width=\"10\" height=\"1000\" fill=\"red\"/></svg>")
          image (ImageIO/read (ByteArrayInputStream. (js.svg/svg-string->bytes svg)))]
      (is (<= (.getHeight image) 6000)
          "a 1:100 svg at the default 1200px width would otherwise rasterize 120,000px tall")
      (is (pos? (.getWidth image))
          "the image is scaled down to fit, not refused"))))

(defn- nested-use-svg
  "An svg whose `depth` levels each `<use>` the level below twice, so it expands to ~2^depth elements."
  [depth]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
       "<defs><rect id=\"a0\" width=\"1\" height=\"1\"/>"
       (apply str (for [i (range 1 depth)]
                    (format "<g id=\"a%d\"><use xlink:href=\"#a%d\"/><use xlink:href=\"#a%d\"/></g>" i (dec i) (dec i))))
       (format "</defs><use xlink:href=\"#a%d\"/></svg>" (dec depth))))

(deftest ^:parallel svg-string->bytes-runs-checks-test
  (testing "svg goes through the checks in svg.checks before Batik renders it"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must not declare a DOCTYPE"
                          (js.svg/svg-string->bytes
                           "<!doctype svg><svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"url\(\) references must be local"
                          (js.svg/svg-string->bytes
                           (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                "<rect width=\"10\" height=\"10\" fill=\"url(data:image/png;base64,AAAA)\"/></svg>"))))))

(deftest svg-string->bytes-builtin-skips-expanded-size-test
  (testing "our own charts are not held to the element budget meant for plugin svg"
    (with-redefs [svg.checks/max-expanded-elements 10]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                            (js.svg/svg-string->bytes (nested-use-svg 6))))
      (is (bytes? (js.svg/svg-string->bytes (nested-use-svg 6) {:builtin? true}))))))

(defn- line-svg [defs path-attrs]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"100\">" defs
       "<path d=\"M10 50 L50 50 L90 50\" stroke=\"black\" stroke-width=\"4\" " path-attrs "/></svg>"))

(def ^:private marker-defs
  "<defs><marker id=\"m\" markerWidth=\"10\" markerHeight=\"10\"><rect width=\"10\" height=\"10\" fill=\"red\"/></marker></defs>")

(deftest svg-string->bytes-strips-dashes-and-markers-test
  (testing "plugin svg is drawn with solid strokes and no markers, however a dash pattern or marker reaches the path
            (Batik holds every dash at once, so a 180-character path took GBs of heap)"
    (let [solid (js.svg/svg-string->bytes (line-svg marker-defs ""))]
      (doseq [[label svg] [["attribute" (line-svg "" "stroke-dasharray=\"2\"")]
                           ["style" (line-svg "" "style=\"fill: none; STROKE-DASHARRAY: 2\"")]
                           ["inherited" (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"100\">"
                                             "<g style=\"stroke-dasharray: 2\"><path d=\"M10 50 L50 50 L90 50\" "
                                             "stroke=\"black\" stroke-width=\"4\"/></g></svg>")]
                           ["markers" (line-svg marker-defs "marker-mid=\"url(#m)\" style=\"marker-end: url(#m)\"")]]]
        (testing label
          (is (= (seq solid) (seq (js.svg/svg-string->bytes svg)))))))
    (testing "our own charts keep theirs"
      (is (not= (seq (js.svg/svg-string->bytes (line-svg "" "") {:builtin? true}))
                (seq (js.svg/svg-string->bytes (line-svg "" "stroke-dasharray=\"2\"") {:builtin? true}))))))
  (testing "a dash pattern the declaration split misses, behind a comment, is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must not hide stroke-dasharray"
                          (js.svg/svg-string->bytes (line-svg "" "style=\"fill: none; /**/stroke-dasharray: 2\""))))))

(deftest svg-string->bytes-times-out-test
  (testing "a transcode past the deadline is halted and the render fails"
    (with-redefs [svg.checks/max-expanded-elements Long/MAX_VALUE
                  js.svg/max-transcode-ms      1]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"took longer than"
                            (js.svg/svg-string->bytes (nested-use-svg 18)))))))

(deftest transcode-with-deadline-does-not-wait-for-painting-test
  (testing "past the deadline the render fails at once, though painting keeps going until it ends on its own"
    (let [done       (promise)
          ;; painting ignores the halt, as Batik does while it paints one node
          transcoder (proxy [PNGTranscoder] []
                       (transcode [_ _] (Thread/sleep 2000)))
          started    (System/nanoTime)]
      (with-redefs [js.svg/max-transcode-ms 50]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"took longer than"
                              (#'js.svg/transcode-with-deadline! transcoder nil nil #(deliver done true)))))
      (is (< (/ (- (System/nanoTime) started) 1e6) 1500))
      (testing "on-done waits for the transcode thread, which still holds the image buffer"
        (is (not (realized? done)))
        (is (true? (deref done 10000 false)))))))

(defn- rect-svg [defs rect-attrs]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"100\">" defs
       "<rect x=\"20\" y=\"20\" width=\"60\" height=\"60\" fill=\"red\" " rect-attrs "/></svg>"))

(deftest ^:parallel svg-string->bytes-ignores-filters-test
  (testing "svg filters are not applied, since Batik can't halt one while it runs"
    (let [plain (js.svg/svg-string->bytes (rect-svg "" ""))
          flood "<filter id=\"f\"><feFlood flood-color=\"blue\"/></filter>"]
      (doseq [[defs attrs] [[flood "filter=\"url(#f)\""]
                            [flood "style=\"filter: url(#f)\""]
                            [(str "<filter id=\"f\">" (apply str (repeat 200 "<feGaussianBlur stdDeviation=\"5\"/>"))
                                  "</filter>")
                             "filter=\"url(#f)\""]]]
        (testing attrs
          (is (= (seq plain) (seq (js.svg/svg-string->bytes (rect-svg defs attrs))))))))))

(deftest ^:parallel parse-svg-sanitizes-characters-test
  (testing "Characters discouraged or not permitted by the xml 1.0 specification are removed. (#"
    (#'js.svg/parse-svg-string
     "<svg xmlns=\"http://www.w3.org/2000/svg\">\u001F</svg>")))

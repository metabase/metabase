(ns metabase.channel.render.js.svg-test
  "Testing of the svgs produced by the graal js engine and the static-viz bundle. The model is

  query-results -> js engine with bundle -> svg-string -> svg png renderer

  the svg png renderer does not understand nested html elements so we ensure that there are no divs, spans, etc in the
  resulting svg."
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.channel.render.js.graal :as js.graal]
   [metabase.channel.render.js.svg :as js.svg]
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
   (org.graalvm.polyglot Context)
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

(deftest svg-string->bytes-bounds-embedded-image-size-test
  (binding [js.svg/*chart-size* {:width 20 :height 20}]
    (testing "an embedded image that would decode past the pixel budget is refused before Batik decodes it (a
              compressed image inside the result-string cap can otherwise demand hundreds of MB of host heap)"
      (doseq [attr ["xlink:href" "href"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Embedded images would decode to"
                              (js.svg/svg-string->bytes (data-uri-svg (png-data-uri 8000) attr)))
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
                                  (js.svg/svg-string->bytes (data-uri-svg data-uri "xlink:href")))
                (subs data-uri 0 20)))))
      (testing "a data: URI on any other element is refused — Batik would load a nested svg document (and its
                DOCTYPE) through its own loader, bypassing the outer DOCTYPE check"
        (doseq [inner [(str "<use xlink:href=\"" nested "#r\"/>")
                       (str "<linearGradient id=\"lg\" xlink:href=\"" nested "#g\"/>"
                            "<rect width=\"10\" height=\"10\" fill=\"url(#lg)\"/>")]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only image elements may embed data: URIs"
                                (js.svg/svg-string->bytes
                                 (str "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"10\" height=\"10\">"
                                      inner "</svg>"))))))
      (testing "a CSS url() reference to a data: URI is refused too — Batik resolves fill/style/filter/mask/clip-path
                references through the same loader"
        (doseq [attr ["fill" "filter" "mask" "clip-path"]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"url\(\) references must be local"
                                (js.svg/svg-string->bytes
                                 (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                      "<rect width=\"10\" height=\"10\" " attr "=\"url(" nested "#g)\"/></svg>")))
              attr))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"url\(\) references must be local"
                              (js.svg/svg-string->bytes
                               (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                    "<rect width=\"10\" height=\"10\" style=\"fill: url( '" nested "#g' )\"/></svg>")))
            "inline style, with the quoting and spacing CSS allows")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CSS escapes are not allowed"
                              (js.svg/svg-string->bytes
                               (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                                    "<rect width=\"10\" height=\"10\" fill=\"\\75 rl(#x)\"/></svg>")))
            "a CSS escape that could spell url( past the scan"))
      (testing "a local url(#id) reference — how charts use gradients and clip paths — still renders"
        (is (bytes? (js.svg/svg-string->bytes
                     (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
                          "<linearGradient id=\"lg\"><stop offset=\"0\" stop-color=\"red\"/></linearGradient>"
                          "<rect width=\"10\" height=\"10\" fill=\"url(#lg)\" style=\"stroke: url( #lg )\"/></svg>"))))))
    (testing "a small embedded image within the budget still renders"
      (is (bytes? (js.svg/svg-string->bytes (data-uri-svg (png-data-uri 64) "xlink:href")))))))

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
    (mt/with-dynamic-fn-redefs [js.svg/check-embedded-resources! (constantly nil)]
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

(deftest ^:parallel svg-string->bytes-bounds-expanded-size-test
  (testing "an svg whose nested <use>s expand past the element budget is refused before transcoding"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                          (js.svg/svg-string->bytes (nested-use-svg 30)))))
  (testing "modest <use> nesting still renders"
    (is (bytes? (js.svg/svg-string->bytes (nested-use-svg 8))))))

(deftest svg-string->bytes-builtin-skips-expanded-size-test
  (testing "our own charts are not held to the element budget meant for plugin svg"
    (with-redefs [js.svg/max-expanded-elements 10]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expands to more than"
                            (js.svg/svg-string->bytes (nested-use-svg 6))))
      (is (bytes? (js.svg/svg-string->bytes (nested-use-svg 6) {:builtin? true}))))))

(deftest svg-string->bytes-times-out-test
  (testing "a transcode past the deadline is halted and the render fails"
    (with-redefs [js.svg/max-expanded-elements Long/MAX_VALUE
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

(deftest svg-string->bytes-refuses-doctype-test
  (testing "an svg declaring a DOCTYPE or entities is refused before parsing"
    (doseq [svg [(str "<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY a \"aaaa\">]>"
                      "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"><text>&a;</text></svg>")
                 (str "<!doctype svg><svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must not declare a DOCTYPE"
                            (js.svg/svg-string->bytes svg))))))

(deftest untrusted-plugin-context-loads-slim-bundle-test
  (testing "the plugin isolate context loads the slim custom-viz bundle, exposing the interface surface it needs"
    (js.graal/do-with-untrusted-plugin-context
     (fn [^Context ctx]
       (doseq [fn-name ["renderChartJSON" "initializeContextJSON" "registerCustomVizPlugin"]]
         (is (= "function" (.asString (.eval ctx "js" (str "typeof MetabaseStaticViz." fn-name))))
             (str "slim bundle should expose MetabaseStaticViz." fn-name)))
       ;; getCellBackgroundColorsJSON is only exported by the full bundle (only the builtin pool's table
       ;; rendering calls it), so its absence proves the slim bundle is what got loaded here.
       (is (= "undefined" (.asString (.eval ctx "js" "typeof MetabaseStaticViz.getCellBackgroundColorsJSON")))
           "the full static-viz bundle (getCellBackgroundColorsJSON present) leaked into the plugin context")))))

(deftest untrusted-builtin-context-loads-full-bundle-test
  (testing "the builtin isolate pool loads the full static-viz bundle, including the table-rendering surface"
    (js.graal/do-with-untrusted-builtin-context
     (fn [^Context ctx]
       (doseq [fn-name ["renderChartJSON" "getCellBackgroundColorsJSON"]]
         (is (= "function" (.asString (.eval ctx "js" (str "typeof MetabaseStaticViz." fn-name))))
             (str "full bundle should expose MetabaseStaticViz." fn-name)))))))

(deftest builtin-and-plugin-pools-are-taint-separated-test
  (testing "globals set in a plugin context are invisible to builtin contexts (isolated realms on the shared engine)"
    (js.graal/do-with-untrusted-plugin-context
     (fn [^Context ctx]
       (.eval ctx "js" "globalThis.__taint_marker = 'tainted'")))
    (js.graal/do-with-untrusted-builtin-context
     (fn [^Context ctx]
       (is (= "undefined" (.asString (.eval ctx "js" "typeof globalThis.__taint_marker")))
           "plugin-context globals must not leak into builtin contexts")))))

(deftest untrusted-plugin-context-is-fresh-per-render-test
  (testing "each plugin render gets a fresh context, so what one plugin render leaves behind never reaches the next"
    (js.graal/do-with-untrusted-plugin-context
     (fn [^Context ctx]
       (.eval ctx "js" "globalThis.__taint_marker = 'tainted'; Array.prototype.__patched = true;")))
    (js.graal/do-with-untrusted-plugin-context
     (fn [^Context ctx]
       (is (= "undefined" (.asString (.eval ctx "js" "typeof globalThis.__taint_marker"))))
       (is (= "undefined" (.asString (.eval ctx "js" "typeof Array.prototype.__patched"))))))))

(deftest ^:parallel parse-svg-sanitizes-characters-test
  (testing "Characters discouraged or not permitted by the xml 1.0 specification are removed. (#"
    (#'js.svg/parse-svg-string
     "<svg xmlns=\"http://www.w3.org/2000/svg\">\u001F</svg>")))

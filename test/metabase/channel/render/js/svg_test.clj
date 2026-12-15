(ns metabase.channel.render.js.svg-test
  "Testing of the svgs produced by the graal js engine and the static-viz bundle. The model is

  query-results -> js engine with bundle -> svg-string -> svg png renderer

  the svg png renderer does not understand nested html elements so we ensure that there are no divs, spans, etc in the
  resulting svg."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.render.js.svg :as js.svg])
  (:import
   (com.sun.net.httpserver HttpHandler HttpServer)
   (java.awt Color)
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream ByteArrayOutputStream File FileOutputStream)
   (java.net InetAddress InetSocketAddress)
   (java.util Base64)
   (java.util.jar JarEntry JarOutputStream)
   (javax.imageio ImageIO)
   (org.apache.batik.anim.dom SAXSVGDocumentFactory SVGOMDocument)
   (org.apache.batik.transcoder TranscoderException)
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

(defn- data-uri ^String [^String mime ^bytes bs]
  (str "data:" mime ";base64," (.encodeToString (Base64/getEncoder) bs)))

(defn- svg-data-uri ^String [^String svg]
  (data-uri "image/svg+xml" (.getBytes svg "UTF-8")))

(def ^:private red-svg
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\">"
       "<rect id=\"r\" width=\"10\" height=\"10\" fill=\"red\"/>"
       "<linearGradient id=\"g\"><stop offset=\"0\" stop-color=\"red\"/></linearGradient></svg>"))

(defn- do-with-spy-server
  "Returns `[(f base-url) paths-requested]`; every request is answered with something red."
  [f]
  (let [hits   (atom [])
        server (HttpServer/create (InetSocketAddress. (InetAddress/getLoopbackAddress) 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [path  (.. exchange getRequestURI getPath)
                              svg?  (str/ends-with? path ".svg")
                              ^bytes body (if svg?
                                            (.getBytes ^String red-svg "UTF-8")
                                            (solid-png-bytes Color/RED))]
                          (swap! hits conj path)
                          (.add (.getResponseHeaders exchange) "Content-Type" (if svg? "image/svg+xml" "image/png"))
                          (.sendResponseHeaders exchange 200 (alength body))
                          (with-open [os (.getResponseBody exchange)]
                            (.write os body))))))
    (.start server)
    (try
      (let [result (f (str "http://127.0.0.1:" (.getPort (.getAddress server))))]
        [result @hits])
      (finally
        (.stop server 0)))))

(defn- red-jar-entry-url
  ^String []
  (let [f (doto ^File (File/createTempFile "metabase-svg-test" ".jar") (.deleteOnExit))]
    (with-open [jos (JarOutputStream. (FileOutputStream. f))]
      (.putNextEntry jos (JarEntry. "x.png"))
      (.write jos (solid-png-bytes Color/RED))
      (.closeEntry jos))
    (str "jar:file:" (.getAbsolutePath f) "!/x.png")))

(defn- svg-10x10 [& body]
  (apply str
         "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" "
         "width=\"10\" height=\"10\">"
         (concat body ["</svg>"])))

(defn- shape-svg [attrs]
  (svg-10x10 "<rect x=\"0\" y=\"0\" width=\"10\" height=\"10\" " attrs "/>"))

(def ^:private http-reference-svgs
  {"fill=url(http:)"
   (fn [base] (shape-svg (str "fill=\"url(" base "/paint.svg#g)\"")))

   "style=fill:url(http:)"
   (fn [base] (shape-svg (str "style=\"fill:url(" base "/style.svg#g)\"")))

   "<image> with an http: href"
   (fn [base] (image-svg (str base "/image.png")))

   "<use> of an http: svg"
   (fn [base] (svg-10x10 "<use xlink:href=\"" base "/use.svg#r\"/>"))

   "a data: svg <image> that itself holds an http: image"
   (fn [base] (image-svg (svg-data-uri (image-svg (str base "/nested.png")))))

   "an <image> between chart paths"
   (fn [base]
     (svg-10x10 "<path d=\"M0 0h10v10H0z\" fill=\"#fff\"></path>"
                "<image xlink:href=\"" (svg-data-uri (image-svg (str base "/between.png")))
                "\" x=\"0\" y=\"0\" width=\"10\" height=\"10\"/>"
                "<path d=\"M0 0\" fill=\"#fff\"></path>"))})

(deftest ^:parallel svg-string->bytes-fetches-nothing-test
  (testing "no reference in a static-viz svg makes the server fetch anything, and rendering still ends cleanly"
    (doseq [[label make-svg] http-reference-svgs]
      (testing label
        (let [[pixel hits] (do-with-spy-server (comp render-center-pixel make-svg))]
          (is (= [] hits)
              "the local listener must not be contacted")
          (is (not= [255 0 0] pixel)
              "nothing external may be painted into the output")))))
  (testing "file: and jar:file: hrefs are not read, whether direct or nested in a data: svg"
    (let [secret (doto ^File (File/createTempFile "metabase-svg-test" ".png") (.deleteOnExit))
          _      (io/copy (solid-png-bytes Color/RED) secret)
          file   (str "file://" (.getAbsolutePath secret))
          jar    (red-jar-entry-url)]
      (doseq [href [file jar (svg-data-uri (image-svg file)) (svg-data-uri (image-svg jar))]]
        (testing (subs href 0 (min 40 (count href)))
          (is (not= [255 0 0] (render-center-pixel (image-svg href)))))))))

(deftest ^:parallel svg-string->bytes-renders-data-images-test
  (let [green (data-uri "image/png" (solid-png-bytes Color/GREEN))]
    (is (= [0 255 0] (render-center-pixel (image-svg green))))
    (testing "inside a nested data: svg"
      (is (= [0 255 0] (render-center-pixel (image-svg (svg-data-uri (image-svg green)))))))))

(deftest ^:parallel transcoder-refuses-external-resources-even-with-a-document-uri-test
  (testing "the transcoder's own policy refuses external resources; it does not lean on the document having no URI"
    (doseq [[label make-svg] http-reference-svgs]
      (testing label
        (let [[_ hits] (do-with-spy-server
                        (fn [base]
                          (let [factory  (SAXSVGDocumentFactory. "org.apache.xerces.parsers.SAXParser")
                                svg      (ByteArrayInputStream. (.getBytes ^String (make-svg base) "UTF-8"))
                                document (.createDocument factory (str base "/chart.svg") svg)]
                            (try
                              (#'js.svg/render-svg document)
                              (catch TranscoderException _ ::blocked)))))]
          (is (= [] hits)))))))

(deftest ^:parallel parse-svg-sanitizes-characters-test
  (testing "Characters discouraged or not permitted by the xml 1.0 specification are removed. (#"
    (#'js.svg/parse-svg-string
     "<svg xmlns=\"http://www.w3.org/2000/svg\">\u001F</svg>")))

(defn- small-multiples-series
  "People per week for three plans, drawn as a line chart with `settings`."
  [settings]
  (let [column (fn [column-name base-type source]
                 {:name           column-name
                  :display_name   column-name
                  :base_type      base-type
                  :effective_type base-type
                  :source         source})]
    [{:card {:display                "line"
             :visualization_settings settings}
      :data {:cols [(column "plan" :type/Text "breakout")
                    (column "week" :type/Text "breakout")
                    (column "people" :type/Integer "aggregation")]
             :rows (for [[plan people] [["Free" 5] ["Pro" 3] ["Team" 1]]
                         week          ["Week 1" "Week 2" "Week 3"]]
                     [plan week people])}}]))

(defn- rendered-png-size
  "The `[width height]` of the PNG that `settings` render to."
  [settings]
  (let [{:keys [content]} (js.svg/*javascript-visualization* (small-multiples-series settings) settings)
        image             (ImageIO/read (ByteArrayInputStream. (js.svg/svg-string->bytes content)))]
    [(.getWidth image) (.getHeight image)]))

(deftest ^:parallel small-multiples-render-test
  (testing "a chart per group, one above another, renders to one PNG that is taller than the card's single chart"
    (let [settings         {"graph.dimensions" ["week" "plan"]
                            "graph.metrics"    ["people"]}
          [width height]   (rendered-png-size settings)
          [width' height'] (rendered-png-size (assoc settings "small_multiples.column" "plan"))]
      (is (= width width'))
      (is (< (* 1.5 height) height')))))

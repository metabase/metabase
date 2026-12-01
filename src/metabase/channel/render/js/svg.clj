(ns metabase.channel.render.js.svg
  "Functions to render charts as svg strings by invoking the static-viz JavaScript bundle (built by `bun run
  build-static-viz`) through [[metabase.channel.render.js.protocol]], which runs the JS on a pooled in-process
  GraalVM context. This namespace has wrapper functions that build the argument map, call the corresponding
  protocol function, and rasterize the resulting SVG to PNG bytes via Batik."
  (:require
   [clojure.string :as str]
   [hiccup.util :as hiccup.util]
   [metabase.appearance.core :as appearance]
   [metabase.channel.render.image-buffer :as image-buffer]
   [metabase.channel.render.js.protocol :as js.protocol]
   [metabase.channel.render.js.renderer :as renderer]
   [metabase.channel.render.js.svg.checks :as svg.checks]
   [metabase.channel.render.style :as style]
   [metabase.lib-be.core :as lib-be]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream)
   (java.lang.reflect Field)
   (java.nio.charset StandardCharsets)
   (org.apache.batik.anim.dom SAXSVGDocumentFactory SVGOMDocument)
   (org.apache.batik.bridge Bridge BridgeContext FilterBridge UserAgent)
   (org.apache.batik.bridge.svg12 SVG12BridgeContext)
   (org.apache.batik.css.parser DefaultDocumentHandler Parser)
   (org.apache.batik.gvt GraphicsNode)
   (org.apache.batik.transcoder SVGAbstractTranscoder SVGAbstractTranscoder$SVGAbstractTranscoderUserAgent TranscoderInput TranscoderOutput)
   (org.apache.batik.transcoder.image PNGTranscoder)
   (org.apache.batik.util HaltingThread ParsedURL SVGConstants)
   (org.w3c.css.sac CSSException)
   (org.w3c.dom Element Node)))

(set! *warn-on-reflection* true)

(defn- post-process
  "Mutate in place the elements of the svg document. Remove the fill=transparent attribute in favor of
  fill-opacity=0.0. Our svg image renderer only understands the latter. Mutation is unfortunately necessary as the
  underlying tree of nodes is inherently mutable"
  [^SVGOMDocument svg-document & post-fns]
  (loop [s [(.getDocumentElement svg-document)]]
    (when-let [^Node node (peek s)]
      (let [s' (let [nodelist (.getChildNodes node)
                     length   (.getLength nodelist)]
                 (apply conj (pop s)
                        ;; reverse the nodes for the stack so it goes down first child first
                        (map #(.item nodelist %) (reverse (range length)))))]
        (run! #(% node) post-fns)
        (recur s'))))
  svg-document)

(defn- fix-fill
  "The batik svg renderer does not understand fill=\"transparent\" so we must change that to
  fill-opacity=\"0.0\". Previously was just doing a string replacement but now is a proper tree walk fix."
  [^Node node]
  (letfn [(element? [x] (instance? Element x))]
    (if (and (element? node)
             (.hasAttribute ^Element node "fill")
             (= (.getAttribute ^Element node "fill") "transparent"))
      (doto ^Element node
        (.removeAttribute "fill")
        (.setAttribute "fill-opacity" "0.0"))
      node)))

(defn- clear-style-node
  "The echarts library (whose output we get via the [[*javascript-visualization*]] function) adds a `<style>` tag that
  we don't need. It has some invalid styles that Batik warns about, but they're all for :hover states, which have no
  meaning or effect in the static-viz context anyway."
  [^Node node]
  (letfn [(element? [x] (instance? Element x))]
    ;; matched by namespace, not node name, which is "svg:style" for a prefixed tag that Batik still applies
    (if (and (element? node)
             (= SVGConstants/SVG_NAMESPACE_URI (.getNamespaceURI node))
             (= "style" (.getLocalName node)))
      (doto ^Element node
        (.setTextContent ""))
      node)))

(def ^:private costly-style-properties
  "Properties Batik draws at a cost the svg's size doesn't bound. A dash pattern cuts a stroke into path length / pattern
  length dashes and holds the outline of every one at once (a 180-character path took GBs of heap), and a marker is
  drawn again at every vertex."
  #{"stroke-dasharray" "marker" "marker-start" "marker-mid" "marker-end"})

(defn- style-properties
  "Names of the properties Batik's CSS parser reads from `style`, lower-cased."
  [^String style]
  (let [names  (volatile! #{})
        parser (doto (Parser.)
                 (.setDocumentHandler (proxy [DefaultDocumentHandler] []
                                        (property [property-name _value _important?]
                                          (vswap! names conj (u/lower-case-en property-name))))))]
    (try
      (.parseStyleDeclaration parser style)
      (catch CSSException _
        ;; Batik fails the render on a style it can't parse; refuse it here, since the names read so far may be partial
        (throw (ex-info (i18n/tru "SVG has a style attribute that can''t be parsed")
                        {:type ::style-refused}))))
    @names))

(defn- strip-costly-styles
  "Remove [[costly-style-properties]] from a plugin's svg element, so dashed lines are drawn solid and markers not at
  all. `<style>` elements are cleared and external stylesheets refused, so the attributes and the `style` attribute of
  each element are the only places they can be set."
  [^Node node]
  (when (instance? Element node)
    (let [^Element el node]
      (run! #(.removeAttribute el %) costly-style-properties)
      (when (.hasAttribute el "style")
        (let [kept (->> (str/split (.getAttribute el "style") #";")
                        (remove #(contains? costly-style-properties
                                            (u/lower-case-en (str/trim (first (str/split % #":" 2))))))
                        (str/join ";"))]
          (.setAttribute el "style" kept)
          ;; the split above doesn't know CSS strings and comments; check what Batik's own parser reads
          (when (some costly-style-properties (style-properties kept))
            (throw (ex-info (i18n/tru "SVG style attributes must not hide stroke-dasharray or marker properties")
                            {:type ::style-refused})))))))
  node)

(defn- sanitize-svg
  "Using a regex of negated allowed characters according to the XML 1.0 spec, replace disallowed characters with an
  empty string."
  [svg-string]
  (let [allowed-chars (re-pattern (str "[^"
                                       "\u0009"
                                       "\u000A"
                                       "\u000D"
                                       "\u0020-\uD7FF"
                                       "\uE000-\uFFFD"
                                       "\u10000-\u10FFFF"
                                       "]"))]
    (str/replace svg-string allowed-chars "")))

(defn- parse-svg-string [^String s]
  (let [s (sanitize-svg s)
        _ (svg.checks/refuse-doctype! s)
        factory (SAXSVGDocumentFactory. "org.apache.xerces.parsers.SAXParser")]
    (with-open [is (ByteArrayInputStream. (.getBytes ^String s StandardCharsets/UTF_8))]
      ;; The document deliberately gets no base URI so that Batik will not fetch any external references or local files
      (.createDocument factory nil is))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^:private *svg-render-width*
  "Width to render svg images. Intentionally large to improve quality. Consumers should be aware and resize as
  needed. Email should include width tags; slack automatically resizes inline and provides a nice detail view when
  clicked."
  (float 1200))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^:private *svg-render-height*
  "Height to render svg images. If not bound, will preserve aspect ratio of original image."
  nil)

(def ^:private max-aspect-render-height
  "Ceiling on the raster height when no explicit height is given and it follows the svg's aspect ratio (email/Slack).
  The svg may come from an untrusted custom-viz plugin, and a 1:1000 svg at [[*svg-render-width*]] would otherwise
  allocate a ~5 GB raster on the host heap. Batik scales the image down to fit rather than failing."
  (float 6000))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *chart-size*
  "When bound to a map `{:width <px> :height <px>}`, isomorphic (ECharts) charts rendered via
  [[*javascript-visualization*]] use `:width`/`:height` as their intrinsic (logical) SVG
  dimensions, and PNG rasterization targets those same dimensions (stretching to fit). Used to
  make a backend chart fill an explicit pixel box -- e.g. a dashboard grid cell -- the way the
  frontend does. When nil, keeps the legacy behavior (fixed width, aspect-preserving height).

  An optional `:scale` (default 1) multiplies *only the raster* dimensions: the chart is still
  laid out at `:width`x`:height` (so fonts, labels, and spacing are unchanged), but the SVG is
  rasterized to `scale`x more pixels -- i.e. supersampling for a crisper image at the same on-page
  size, without relaying the chart out smaller.

  An optional `:fit-within?` (default false) tells legended charts to treat `:width`x`:height` as
  the exact output box -- fitting the legend *inside* it rather than stacking it on top (which
  returns an SVG taller than requested and makes it shrink to fit). Used by the PDF renderer so a
  chart fills its grid cell's full width.

  An optional `:grid-size` `{:width <cols> :height <rows>}` is the dashcard's dashboard grid size
  (`size_x`/`size_y`). Used by the PDF renderer so size-dependent settings (e.g. auto axis titles)
  match the dashboard, independent of the print cell's pixel box."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *svg-background-color*
  "Background color for rendered PNG images. Set to nil for transparent background.
  Defaults to white to ensure charts are readable in dark mode email clients."
  java.awt.Color/WHITE)

(def ^:private ignore-filter-bridge
  "Bridge for `<filter>` that paints the filtered element unfiltered. Batik can't halt a filter while it runs it, and
  a chain of a few dozen blurs runs for minutes, so svg filters are not applied at all."
  (reify FilterBridge
    (getNamespaceURI [_] SVGConstants/SVG_NAMESPACE_URI)
    (getLocalName [_] SVGConstants/SVG_FILTER_TAG)
    (getInstance [this] this)
    (createFilter [_ _ _ _ filtered-node]
      (.getGraphicsNodeRable ^GraphicsNode filtered-node true))))

(defn- filterless-bridge-context
  "The bridge context Batik would create for a document, with [[ignore-filter-bridge]] registered over the default
  `<filter>` bridge. Batik registers its bridges when the document is set, after creating the context, so this
  overrides `registerSVGBridges`."
  ^BridgeContext [^UserAgent user-agent svg12?]
  (if svg12?
    (proxy [SVG12BridgeContext] [user-agent]
      (registerSVGBridges []
        (let [^BridgeContext this this]
          (proxy-super registerSVGBridges)
          (.putBridge this ^Bridge ignore-filter-bridge))))
    (proxy [BridgeContext] [user-agent]
      (registerSVGBridges []
        (let [^BridgeContext this this]
          (proxy-super registerSVGBridges)
          (.putBridge this ^Bridge ignore-filter-bridge))))))

(def ^:private ^Field user-agent-field
  (doto (.getDeclaredField SVGAbstractTranscoder "userAgent")
    (.setAccessible true)))

(defn- reusing-buffers-transcoder
  "A [[PNGTranscoder]] whose output ARGB raster is borrowed from the shared [[metabase.channel.render.image-buffer]]
  pool instead of freshly allocated. Batik calls `createImage` once to mint the (often several-MB) result buffer; we
  hand it a pooled one and record it in `acquired` (a 1-element atom) so the caller can release it after `transcode`.
  It also applies no svg filters, see [[ignore-filter-bridge]]."
  ^PNGTranscoder [acquired]
  (proxy [PNGTranscoder] []
    (createImage [w h]
      (let [img (image-buffer/acquire w h)]
        (reset! acquired img)
        img))
    (createBridgeContext [^SVGOMDocument doc]
      (filterless-bridge-context (.get user-agent-field this) (.isSVG12 doc)))))

(defn- loadable-resource? [^ParsedURL url]
  (and (= "data" (.getProtocol url))
       (contains? svg.checks/loadable-media-types (some-> (.getContentType url) u/lower-case-en))))

(defn- restrict-resource-loads!
  "Give `transcoder` a user agent that refuses to load anything but [[loadable-resource?]]. Every load Batik makes
  (`href`, CSS `url()` and `@import`, fonts, color profiles) asks the user agent first, so this holds for references
  the markup checks miss. The constructor creates the user agent, too early for a proxy override, so it is replaced."
  [^SVGAbstractTranscoder transcoder]
  (.set user-agent-field transcoder
        (proxy [SVGAbstractTranscoder$SVGAbstractTranscoderUserAgent] [transcoder]
          (checkLoadExternalResource [^ParsedURL resource-url _document-url]
            (when-not (loadable-resource? resource-url)
              (throw (SecurityException. (str "Refused to load " (.getProtocol resource-url) " resource"))))))))

(def ^:private max-transcode-ms
  "Deadline for a transcode; past it the transcode is halted and the render fails."
  30000)

(defn- transcode-with-deadline!
  "Transcode on its own thread, calling `on-done` on that thread once it finishes."
  [^PNGTranscoder transcoder ^TranscoderInput in ^TranscoderOutput out on-done]
  (let [error  (atom nil)
        thread (doto (HaltingThread. ^Runnable (fn []
                                                 (try
                                                   (.transcode transcoder in out)
                                                   (catch Throwable e
                                                     (reset! error e))
                                                   (finally
                                                     (on-done)))))
                 (.setDaemon true))]
    (.start thread)
    (.join thread (long max-transcode-ms))
    (when (.isAlive thread)
      ;; Batik checks for a halt between nodes and tiles, but not within one, so don't wait for the thread to stop
      (.halt thread)
      (throw (ex-info (i18n/tru "SVG took longer than {0} ms to render" max-transcode-ms)
                      {:type ::render-timed-out})))
    (when-let [e @error]
      (throw e))))

(defn- render-svg
  ^bytes [^SVGOMDocument svg-document builtin?]
  (style/register-fonts-if-needed!)
  (svg.checks/check-embedded-resources! svg-document)
  (with-open [os (ByteArrayOutputStream.)]
    (let [^SVGOMDocument fixed-svg-doc (if builtin?
                                         (post-process svg-document fix-fill clear-style-node)
                                         (post-process svg-document fix-fill clear-style-node strip-costly-styles))
          in                           (TranscoderInput. fixed-svg-doc)
          out                          (TranscoderOutput. os)
          acquired                     (atom nil)
          transcoder                   (doto (reusing-buffers-transcoder acquired) restrict-resource-loads!)
          ;; `:scale` (default 1) supersamples the raster only -- the SVG is laid out at the
          ;; logical :width/:height but rasterized to scale-times more pixels.
          scale                        (:scale *chart-size* 1)
          render-width                 (float (or (some-> (:width *chart-size*) (* scale)) *svg-render-width*))
          render-height                (some-> (or (some-> (:height *chart-size*) (* scale)) *svg-render-height*) float)]
      (.addTranscodingHint transcoder PNGTranscoder/KEY_WIDTH render-width)
      (if render-height
        (.addTranscodingHint transcoder PNGTranscoder/KEY_HEIGHT render-height)
        (.addTranscodingHint transcoder PNGTranscoder/KEY_MAX_HEIGHT max-aspect-render-height))
      (when *svg-background-color*
        (.addTranscodingHint transcoder PNGTranscoder/KEY_BACKGROUND_COLOR *svg-background-color*))
      ;; Return the borrowed buffer to the pool once the transcode thread is done with it, which can be after a
      ;; timeout. Guarded so a release failure can't mask a transcode error.
      (transcode-with-deadline! transcoder in out #(try (image-buffer/release @acquired) (catch Throwable _))))
    (.toByteArray os)))

(defn svg-string->bytes
  "Convert a string (from svg rendering) an svg document then return the bytes. Pass `:builtin? true` only for svg our
  own charts produced; it skips the budgets and the dash and marker stripping meant for svg from custom-viz plugins."
  ([s]
   (svg-string->bytes s nil))
  ([s {:keys [builtin?]}]
   (let [svg-document (parse-svg-string s)]
     (when-not builtin?
       (svg.checks/refuse-svg-fonts! svg-document)
       (svg.checks/check-expanded-size! svg-document))
     (render-svg svg-document builtin?))))

(defn funnel
  "Clojure entrypoint to render a funnel chart. Data should be vec of [[Step Measure]] where Step is

    {:name name :format format-options}

  and Measure is {:format format-options} and you go and look to
  frontend/src/metabase/static-viz/components/FunnelChart/types.ts for the actual format options. Returns a byte array
  of a png file."
  [data settings]
  (-> (js.protocol/chart (renderer/renderer)
                         {:kind          "funnel"
                          :data          data
                          :settings      settings
                          :tokenFeatures (premium-features/token-features)})
      :content
      (svg-string->bytes {:builtin? true})))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(defn ^:dynamic *javascript-visualization*
  "Clojure entrypoint to render javascript visualizations. This functions is dynanic only for testing purposes.
   `custom-viz-bundles` is an optional seq of `{:identifier str :plugin-id int :source str}` maps for custom
   visualization plugins; when present, rendering happens on an isolated context with the plugin bundles
   evaluated and registered first. The result carries `:builtin? true` only when no plugin bundle took part, so
   [[svg-string->bytes]] skips its budget for our own charts alone."
  [cards-with-data dashcard-viz-settings custom-viz-bundles]
  (let [input {:rawSeries        cards-with-data
               :dashcardSettings dashcard-viz-settings
               :options          (cond-> {:applicationColors (appearance/application-colors)
                                          :startOfWeek (lib-be/start-of-week)
                                          :customFormatting (appearance/custom-formatting)
                                          :tokenFeatures (premium-features/token-features)
                                          :locale (i18n/user-locale-string)}
                                   *chart-size*
                                   (assoc :width (:width *chart-size*)
                                          :height (:height *chart-size*)
                                          :fitWithinBounds (boolean (:fit-within? *chart-size*))
                                          :gridSize (:grid-size *chart-size*)))}]
    (-> (if (seq custom-viz-bundles)
          (js.protocol/chart-with-custom-viz (renderer/renderer) input custom-viz-bundles)
          (js.protocol/chart (renderer/renderer) input))
        (update :type (fnil keyword "unknown"))
        (assoc :builtin? (empty? custom-viz-bundles)))))

(defn gauge
  "Clojure entrypoint to render a gauge chart. Returns a byte array of a png file"
  [card data]
  (-> (js.protocol/chart (renderer/renderer)
                         {:kind          "gauge"
                          :card          card
                          :data          data
                          :tokenFeatures (premium-features/token-features)})
      :content
      (svg-string->bytes {:builtin? true})))

(def ^:private icon-paths
  {:dashboard "M32 28a4 4 0 0 1-4 4H4a4.002 4.002 0 0 1-3.874-3H0V4a4 4 0 0 1 4-4h25a3 3 0 0 1 3 3v25zm-4 0V8H4v20h24zM7.273 18.91h10.182v4.363H7.273v-4.364zm0-6.82h17.454v4.365H7.273V12.09zm13.09 6.82h4.364v4.363h-4.363v-4.364z"
   :bell      "M14.254 5.105c-7.422.874-8.136 7.388-8.136 11.12 0 4.007 0 5.61-.824 6.411-.549.535-1.647.802-3.294.802v4.006h28v-4.006c-1.647 0-2.47 0-3.294-.802-.55-.534-.824-3.205-.824-8.013-.493-5.763-3.205-8.936-8.136-9.518a2.365 2.365 0 0 0 .725-1.701C18.47 2.076 17.364 1 16 1s-2.47 1.076-2.47 2.404c0 .664.276 1.266.724 1.7zM11.849 29c.383 1.556 1.793 2.333 4.229 2.333s3.845-.777 4.229-2.333h-8.458z"})

(defn- icon-svg-string
  "Raw SVG for `icon-name` filled with `color`. Both are escaped: `color` is the whitelabel brand color, which is a free
  string an admin can set to anything, and unescaped it can close the `fill` attribute and inject elements of its own
  (SEC-722)."
  [icon-name color]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\"><path d=\"" (hiccup.util/escape-html (get icon-paths icon-name))
       "\" fill=\"" (hiccup.util/escape-html color) "\"/></svg>"))

(defn icon
  "Entrypoint for rendering an SVG icon as a PNG, with a specific color"
  [icon-name color]
  (let [svg-string (icon-svg-string icon-name color)]
    (binding [*svg-render-width*       (float 33)
              *svg-render-height*      (float 33)
              *svg-background-color*   nil]
      (svg-string->bytes svg-string {:builtin? true}))))

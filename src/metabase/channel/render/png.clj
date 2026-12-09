(ns metabase.channel.render.png
  "Logic for rendering HTML to a PNG.

  Ported by @tlrobinson from
  https://github.com/radkovo/CSSBox/blob/cssbox-4.10/src/main/java/org/fit/cssbox/demo/ImageRenderer.java with
  subsequent code simplification and cleanup by @camsaul

  CSSBox JavaDoc is here: http://cssbox.sourceforge.net/api/index.html"
  (:require
   [hiccup.core :refer [html]]
   [metabase.channel.render.body :as body]
   [metabase.channel.render.style :as style]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match])
  (:import
   (cz.vutbr.web.css CSSFactory CSSProperty$FontStyle MediaSpec NetworkProcessor)
   (java.awt Font GraphicsEnvironment Graphics2D RenderingHints)
   (java.awt.font TextAttribute)
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
   (java.net URL)
   (java.nio.charset StandardCharsets)
   (javax.imageio ImageIO)
   (javax.swing.text StyleContext)
   (org.fit.cssbox.awt GraphicsEngine GraphicsVisualContext)
   (org.fit.cssbox.css CSSNorm DOMAnalyzer DOMAnalyzer$Origin FontSpec FontTable)
   (org.fit.cssbox.io DefaultDOMSource DefaultDocumentSource DocumentSource StreamDocumentSource)
   (org.fit.cssbox.layout BrowserConfig Dimension VisualContext)
   (org.w3c.dom Document)))

(set! *warn-on-reflection* true)

(defn- write-image!
  [^BufferedImage image, ^String format-name, ^ByteArrayOutputStream output-stream]
  (ImageIO/write image format-name output-stream))

(defn- dom-analyzer
  ^DOMAnalyzer [^Document doc, ^StreamDocumentSource doc-source, ^Dimension window-size]
  (doto (DOMAnalyzer. doc (.getURL doc-source))
    (.setMediaSpec (doto (MediaSpec. "screen")
                     (.setDimensions       (.width window-size) (.height window-size))
                     (.setDeviceDimensions (.width window-size) (.height window-size))))
    .attributesToStyles
    (.addStyleSheet nil (CSSNorm/stdStyleSheet)   DOMAnalyzer$Origin/AGENT)
    (.addStyleSheet nil (CSSNorm/userStyleSheet)  DOMAnalyzer$Origin/AGENT)
    (.addStyleSheet nil (CSSNorm/formsStyleSheet) DOMAnalyzer$Origin/AGENT)
    .getStyleSheets))

;;; CSSBox's default `BrowserConfig` resolves every `<img src>` with a bare `URL.openConnection`, and a
;;; `view_as: "image"` table cell puts an attacker-chosen query result in that attribute. So the
;;; config below honors only our own inline `data:` chart images plus `https:` through the SSRF-hardened
;;; [[u.http/fetch-bytes]]; anything else throws `IOException`, which CSSBox catches and logs.

(defonce ^{:private  true
           :doc      "jStyleParser retrieves `<link rel=stylesheet>` and `@import` URLs itself, with a bare
                     `URL.openConnection` that [[browser-config]] never sees. Our documents only ever carry
                     inline styles, so refuse those outright."
           :arglists '([])} refuse-external-stylesheets!
  (let [refused (delay (CSSFactory/setNetworkProcessor
                        (reify NetworkProcessor
                          (fetch [_ url]
                            (throw (IOException. (str "Refusing to load stylesheet: " url)))))))]
    (fn [] @refused)))

(def ^:private allowed-image-content-types #{"image/png" "image/jpeg" "image/gif"})

(defn- https-image-source
  ^DocumentSource [^URL url]
  (if-let [{:keys [content-type], image-bytes :bytes} (u.http/fetch-bytes
                                                       (str url)
                                                       {:allowed-content-types allowed-image-content-types})]
    (StreamDocumentSource. (ByteArrayInputStream. ^bytes image-bytes) url content-type)
    (throw (IOException. (str "Refusing to load image: " url)))))

(defn- image-document-source
  ^DocumentSource [^URL url]
  (case (some-> url .getProtocol u/lower-case-en)
    "data"  (DefaultDocumentSource. url)
    "https" (https-image-source url)
    (throw (IOException. (str "Unsupported image URL scheme: " url)))))

(defn- browser-config
  "CSSBox config whose only route to an image is a `data:` URI or [[u.http/fetch-bytes]]."
  ^BrowserConfig []
  (proxy [BrowserConfig] []
    (createDocumentSource
      ([^URL url] (image-document-source url))
      ([^URL url ^String _content-type] (image-document-source url)))))

(defn- scale-px
  "`px` scaled by `scale`, rounded *up* to a whole pixel so the scaled box never falls short of the
  content it has to hold."
  ^long [px scale]
  (long (Math/ceil (* (double px) (double scale)))))

(defn- painted-px
  "`px` scaled by `scale`, rounded *down* to a whole pixel (at least one) -- the canvas must not reach past
  where the scaled graphics paints. Rounding up leaves a fractional `scale`'s last row/column untouched, and
  that transparent edge fringes grey in viewers that resample without premultiplying (poppler does)."
  ^long [px scale]
  (max 1 (long (Math/floor (* (double px) (double scale))))))

(defn- redraw-at-scale!
  "Re-render the already-laid-out boxes of `graphics-engine` into a fresh image `scale`x the device size
  of `base`, for crisp supersampled output. Returns the new [[BufferedImage]]."
  ^java.awt.image.BufferedImage [^GraphicsEngine graphics-engine ^java.awt.image.BufferedImage base scale]
  (let [big (BufferedImage. (painted-px (.getWidth base) scale)
                            (painted-px (.getHeight base) scale)
                            BufferedImage/TYPE_INT_ARGB)]
    (.setImage graphics-engine big)
    (.redrawBoxes graphics-engine)
    big))

;;; Java draws a string in a physical font only with that font's glyphs, while the logical `sans-serif` takes each
;;; character from the first font in the system's fallback list that has it. When a font with Arabic letters but no
;;; Arabic joining (Noto Sans Math, for one) comes before any Arabic font in that list, Arabic drawn in `sans-serif`
;;; comes out as separate letters. Text with Arabic-script characters is therefore drawn in the bundled Arabic font, as
;;; a Swing composite font whose JDK fallback fonts supply the Latin letters, digits and punctuation that the Arabic
;;; font lacks.

;; `visual-context`'s `create` must refresh the new context's font metrics, as CSSBox's own `create` does with this
;; private method: text boxes read the metrics without updating the context first.
(def ^:private ^java.lang.reflect.Method update-metrics-method
  (doto (.getDeclaredMethod GraphicsVisualContext "updateMetrics" (into-array Class [Graphics2D]))
    (.setAccessible true)))

;; Mirrors `GraphicsVisualContext.createBaseFont` in CSSBox 5.0.2, so that non-Arabic fonts are created as CSSBox
;; creates them. (`proxy-super` would avoid the copy, but it can call the protected method only through reflection.)
(defn- awt-font-style
  "The `java.awt.Font` style for a CSS font weight and style."
  [weight style]
  (cond-> Font/PLAIN
    (FontSpec/representsBold weight)                                  (bit-or Font/BOLD)
    (#{CSSProperty$FontStyle/ITALIC CSSProperty$FontStyle/OBLIQUE} style) (bit-or Font/ITALIC)))

(defn- composite-font
  "`family` in `style` and `size`, as a Swing composite font with the JDK's fallback fonts behind it."
  ^Font [^String family style size]
  (let [sc (StyleContext/getDefaultStyleContext)]
    ;; `getFont` writes the family, style and size into one shared lookup key before it reads its cache, so
    ;; concurrent calls on the shared default context can return each other's font.
    (locking sc
      (.getFont sc family (int style) (int size)))))

(defn- visual-context
  "Returns a CSSBox visual context that creates fonts of [[style/arabic-font-family]] as [[composite-font]]s. The
  contexts it creates for nested boxes do the same. Fonts of every other family are created as CSSBox creates them."
  ^GraphicsVisualContext [^Graphics2D g parent ^BrowserConfig config ^FontTable font-table]
  (proxy [GraphicsVisualContext] [g parent config font-table]
    (create []
      (let [child (visual-context g this (.getConfig ^VisualContext this) (.getFontTable ^VisualContext this))]
        (.copyVisualContext child this)
        (.invoke update-metrics-method child (object-array [g]))
        child))
    (createBaseFont [^String family size weight style]
      (let [awt-style (int (awt-font-style weight style))]
        (if (= family style/arabic-font-family)
          (composite-font family awt-style size)
          (Font. family awt-style (int size)))))))

(defn- render-to-png
  "Render `html` to a [[BufferedImage]] at `width` logical pixels. `scale` > 1 rasterizes to that many
  device pixels for crispness (via scaled device graphics, since CSSBox ignores CSS `zoom`/`transform`).

  `scale` may instead be a function of the laid-out content's width and height in logical px, returning a
  positive factor -- for callers that can only choose one once they know how big the content turned out."
  (^java.awt.image.BufferedImage [^String html width]
   (render-to-png html width 1.0))
  (^java.awt.image.BufferedImage [^String html width scale]
   (style/register-fonts-if-needed!)
   (refuse-external-stylesheets!)
   (with-open [is         (ByteArrayInputStream. (.getBytes html StandardCharsets/UTF_8))
               doc-source (StreamDocumentSource. is nil "text/html; charset=utf-8")]
     ;; `setupGraphics` runs for the measuring layout and again for the redraw, but a function `scale` can't be
     ;; resolved until the first has happened -- so the factor it applies lives here, set just before the redraw.
     (let [device-scale    (volatile! 1.0)
           dimension       (Dimension. width 1)
           doc             (.parse (DefaultDOMSource. doc-source))
           da              (dom-analyzer doc doc-source dimension)
           graphics-engine (proxy [GraphicsEngine] [(.getRoot da) da (.getURL doc-source)]
                             (setupGraphics [^Graphics2D g]
                               (let [s (double @device-scale)]
                                 (when (not= 1.0 s)
                                   (.scale g s s)))
                               (doto g
                                 (.setRenderingHint RenderingHints/KEY_RENDERING
                                                    RenderingHints/VALUE_RENDER_QUALITY)
                                 (.setRenderingHint RenderingHints/KEY_ALPHA_INTERPOLATION
                                                    RenderingHints/VALUE_ALPHA_INTERPOLATION_QUALITY)
                                 (.setRenderingHint RenderingHints/KEY_TEXT_ANTIALIASING
                                                    RenderingHints/VALUE_TEXT_ANTIALIAS_GASP)
                                 (.setRenderingHint RenderingHints/KEY_FRACTIONALMETRICS
                                                    RenderingHints/VALUE_FRACTIONALMETRICS_ON)))
                             ;; replaces GraphicsEngine's own createVisualContext, which also turns kerning on
                             (createVisualContext [config font-table]
                               (let [ctx (visual-context (.getImageGraphics ^GraphicsEngine this) nil config font-table)]
                                 (when (.isUseKerning ^GraphicsEngine this)
                                   (.put (.getDefaultFontAttributes ctx) TextAttribute/KERNING TextAttribute/KERNING_ON))
                                 ctx)))]
       (.setConfig graphics-engine (browser-config))
       (.createLayout graphics-engine dimension)
       (let [base          (.getImage graphics-engine)
             viewport      (.getViewport graphics-engine)
             ;; CSSBox voodoo -- sometimes maximal width < minimal width, no idea why
             content-width (max (int (.getMinimalWidth viewport))
                                (int (.getMaximalWidth viewport)))
             ;; a function `scale` sees the dims a 1:1 render would return: cropped width, full height
             scale         (if (ifn? scale)
                             (double (scale (min content-width (.getWidth base)) (.getHeight base)))
                             (double scale))
             image         (if (= 1.0 scale)
                             base
                             (do (vreset! device-scale scale)
                                 (redraw-at-scale! graphics-engine base scale)))
             crop-width    (scale-px content-width scale)]
         ;; Crop the image to the actual size of the rendered content so that tables don't have a ton of whitespace.
         (if (< crop-width (.getWidth image))
           (.getSubimage image 0 0 crop-width (.getHeight image))
           image))))))

(defn- font-can-fully-render?
  [^Font font s]
  (neg? (.canDisplayUpTo font s)))

(def ^:private get-lato-faces
  (letfn [(get-lato-faces* []
            (let [lato-names #{"Lato Regular" "Lato-Regular" "lato" "lato-regular" "Lato Bold" "Lato Black"}
                  env        (GraphicsEnvironment/getLocalGraphicsEnvironment)]
              (filterv #(lato-names (.getName ^Font %)) (.getAllFonts env))))]
    (memoize get-lato-faces*)))

(defn- lato-can-render?
  [s]
  (let [faces (get-lato-faces)]
    (and (seq faces)
         (every? #(font-can-fully-render? % s) faces))))

(defn- arabic?
  "Whether `s` has a character of the Arabic script."
  [s]
  (boolean (re-find #"\p{IsArabic}" s)))

(defn- wrap-non-lato-chars
  "Wrap characters not supported by every installed Lato face in a span so that we can explicitly set the font to sans-serif,
  or to the bundled Arabic font when the string has a character of the Arabic script. We do this to work around
  unexpected font-fallback behaviours in CSSBox.

  Lato is properly loaded/registered in `metabase.channel.render.style/regiter-fonts!`, which means the
  java.awt GraphicsEnvironment has Lato available as a Physical font. The loaded physical font does not contain
  glyphs to properly render many international characters, and instead of falling back to another font on a per-glyph basis,
  it simply renders a '[?]', which is no good.

  If a given string, inside a `transformable-element` contains any character that isn't Lato-compatible, replace the entire string.
  This is done to make the string as consistent as possible (no mixing fonts in a single string)."
  [content]
  (let [string-wrapper (fn [part]
                         (if (and (string? part)
                                  (not (lato-can-render? part)))
                           [:span {:style (style/style {:font-family (if (arabic? part)
                                                                       (str "'" style/arabic-font-family "', sans-serif")
                                                                       "sans-serif")})}
                            part]
                           part))]
    (match/replace-all content
      [#{:div :span :td :th :tr :table :p :tbody :thead} & _] (mapv string-wrapper &match))))

(mu/defn render-html-to-png :- bytes?
  "Render the Hiccup HTML `content` of a Pulse to a PNG image, returning a byte array."
  (^bytes [rendered-info :- ::body/RenderedPartCard
           width         :- pos-int?]
   (render-html-to-png rendered-info width nil))

  (^bytes [{:keys [content]} :- ::body/RenderedPartCard
           width   :- pos-int?
           options :- [:maybe ::body/options]]
   (try
     (let [padding-x (or (:channel.render/padding-x options) 0)
           padding-y (or (:channel.render/padding-y options) 0)
           scale     (or (:channel.render/scale options) 1.0)
           padding-css (str padding-y "px " padding-x "px")
           ;; Wrap content in a container div with padding to ensure padding is included in content-width
           ;; calculation (body padding gets cropped off by render-to-png)
           padded-content (if (or (pos? padding-x) (pos? padding-y))
                            [:div {:style (style/style {:padding padding-css
                                                        :box-sizing :border-box})}
                             content]
                            content)
           html (html [:html
                       [:body {:style (style/style
                                       {:font-family      "Lato, 'Helvetica Neue', 'Lucida Grande', sans-serif"
                                        :margin           0
                                        :padding          0
                                        :background-color :white})}
                        (wrap-non-lato-chars padded-content)]])]
       (with-open [os (ByteArrayOutputStream.)]
         (-> (render-to-png html width scale)
             (write-image! "png" os))
         (.toByteArray os)))
     (catch Throwable e
       (log/errorf "Error rendering Pulse: %s" (ex-message e))
       (throw e)))))

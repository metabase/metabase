(ns metabase.channel.render.js.svg.checks
  "Checks that refuse an svg before Batik renders it: a DOCTYPE or entity, `data:` URIs other than PNG or JPEG images
  on `<image>`/`<feImage>`, non-local `url()` references and CSS escapes, too many embedded image pixels, too many
  elements or too much text once every `<use>` is expanded, and SVG fonts. Each throws an `ex-info` whose `:type` names
  the refusal."
  (:require
   [clojure.string :as str]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n])
  (:import
   (java.io ByteArrayInputStream)
   (java.util Base64)
   (javax.imageio ImageIO ImageReader)
   (org.apache.batik.anim.dom SVGOMDocument)
   (org.apache.batik.util ParsedURL SVGConstants)
   (org.w3c.dom Element Node NodeList Text)))

(set! *warn-on-reflection* true)

(defn refuse-doctype!
  "Fail the render if the svg declares a DOCTYPE or entity."
  [^String s]
  (when (re-find #"(?i)<!(?:DOCTYPE|ENTITY)" s)
    (throw (ex-info (i18n/tru "SVG documents must not declare a DOCTYPE or entities")
                    {:type ::doctype-refused}))))

(def ^:private loadable-media-types
  "The only resources Batik may load: raster images embedded as `data:` URIs, in a format it can decode. Files, URLs,
  and nested svg documents, whose DOCTYPE would skip [[refuse-doctype!]], are refused however they are referenced."
  #{"image/png" "image/jpeg"})

(defn loadable-data-uri?
  "Whether Batik may load `url`: a `data:` URI with one of the [[loadable-media-types]], parsed as Batik's own loader
  parses it."
  [^ParsedURL url]
  (and (= "data" (.getProtocol url))
       (contains? loadable-media-types (some-> (.getContentType url) u/lower-case-en))))

(def ^:private max-embedded-image-pixels
  "Budget for the decoded size of the raster images an svg embeds as `data:` URIs, summed across the document."
  25000000)

(defn- data-uri-bytes
  "The decoded payload of a `data:<mime>;base64,<data>` URI, or nil when `href` is not one."
  ^bytes [^String href]
  (when (str/starts-with? href "data:")
    (let [[header data] (str/split href #"," 2)]
      (when (and data (str/ends-with? header ";base64"))
        (.decode (Base64/getMimeDecoder) ^String data)))))

(defn- image-dimensions
  "`[width height]` of the PNG or JPEG image encoded in `bytes`, read from its header without decoding pixels, or nil
  when it is in any other format: Batik can't decode the others, and [[loadable-media-types]] refuses them anyway."
  [^bytes bytes]
  (with-open [iis (ImageIO/createImageInputStream (ByteArrayInputStream. bytes))]
    (let [readers (ImageIO/getImageReaders iis)]
      (when (.hasNext readers)
        (let [^ImageReader reader (.next readers)]
          (try
            (when (contains? #{"png" "jpeg"} (u/lower-case-en (.getFormatName reader)))
              (.setInput reader iis)
              [(.getWidth reader 0) (.getHeight reader 0)])
            (finally
              (.dispose reader))))))))

(defn- element-href
  ^String [^Element el]
  (let [xlink (.getAttributeNS el "http://www.w3.org/1999/xlink" "href")]
    (if (str/blank? xlink) (.getAttribute el "href") xlink)))

(def ^:private css-attributes
  "Attributes Batik interprets as CSS: `style`, and the presentation attributes whose values may carry a `url()`
  reference."
  #{"style" "fill" "stroke" "filter" "mask" "clip-path" "marker" "marker-start" "marker-mid" "marker-end" "cursor"})

(defn- check-attribute-references!
  "Refuse a `url()` reference in any non-href attribute of `el` unless it is a local `#fragment` (Batik resolves
  `fill=\"url(data:...)\"`, `style`, `filter`, `mask`, `clip-path` etc. through its document loader too), and refuse
  CSS escapes in [[css-attributes]], which could spell `url(` or `data:` in a way a plain scan would miss."
  [refuse! ^Element el]
  (let [attrs (.getAttributes el)]
    (doseq [i (range (.getLength attrs))
            :let [^Node attr (.item attrs i)
                  attr-name  (or (.getLocalName attr) (.getNodeName attr))
                  value      (.getNodeValue attr)]
            :when (not= "href" attr-name)]
      (doseq [[_ target] (re-seq #"(?i)url\s*\(([^)]*)\)" value)
              :let [target (str/trim (str/replace target #"[\"']" ""))]
              :when (not (str/starts-with? target "#"))]
        (refuse! (i18n/tru "url() references must be local (#id), in attribute {0}" attr-name)
                 {:attribute attr-name}))
      (when (and (contains? css-attributes attr-name) (str/includes? value "\\"))
        (refuse! (i18n/tru "CSS escapes are not allowed, in attribute {0}" attr-name)
                 {:attribute attr-name})))))

(defn check-embedded-resources!
  "Fail the render if any element references a `data:` URI other than as a raster image on `<image>`/`<feImage>` — via
  href or a CSS `url()` (see [[check-attribute-references!]]) — since Batik would load a nested svg, and its DOCTYPE,
  through its own parser, bypassing [[refuse-doctype!]]; if an embedded image isn't a base64 PNG or JPEG, which Batik
  would refuse mid-render; or if the embedded images exceed [[max-embedded-image-pixels]]."
  [^SVGOMDocument svg-document]
  (let [^NodeList nodes (.getElementsByTagNameNS svg-document "*" "*")
        elements        (for [i (range (.getLength nodes))] (.item nodes i))
        refuse!         (fn [message data]
                          (throw (ex-info message (assoc data :type ::embedded-resource-refused))))
        total           (reduce (fn [total ^Element el]
                                  (check-attribute-references! refuse! el)
                                  (let [href (element-href el)]
                                    (if-not (str/starts-with? href "data:")
                                      total
                                      (let [tag (.getLocalName el)]
                                        (when-not (contains? #{"image" "feImage"} tag)
                                          (refuse! (i18n/tru "Only image elements may embed data: URIs, not <{0}>" tag)
                                                   {:element tag}))
                                        (let [url   (ParsedURL. href)
                                              [w h] (when (loadable-data-uri? url)
                                                      (some-> (data-uri-bytes href) image-dimensions))]
                                          (when-not w
                                            (refuse! (i18n/tru "Embedded images must be base64 PNG or JPEG data: URIs")
                                                     {:media-type (.getContentType url)}))
                                          (+ total (* (long w) (long h))))))))
                                0
                                elements)]
    (when (> total (long max-embedded-image-pixels))
      (refuse! (i18n/tru "Embedded images would decode to {0} pixels, more than the {1} allowed"
                         total max-embedded-image-pixels)
               {:pixels total}))))

(defn refuse-svg-fonts!
  "Fail the render if the svg defines an SVG font. Batik paints a glyph's child elements for every character inside a
  single node, where it can't halt, and browsers don't support SVG fonts, so a plugin can't rely on them."
  [^SVGOMDocument svg-document]
  (doseq [tag ["font" "glyph"]]
    (when (pos? (.getLength (.getElementsByTagNameNS svg-document SVGConstants/SVG_NAMESPACE_URI tag)))
      (throw (ex-info (i18n/tru "SVG fonts are not supported")
                      {:type ::svg-font-refused})))))

(def ^:private max-expanded-elements
  "Budget for the svg's element count, counting each `<use>` as a copy of what it references."
  200000)

(def ^:private max-expanded-text-chars
  "Budget for the svg's text, in characters, counting each `<use>` and `<tref>` as a copy of what it references. Batik
  keeps about 1.3 KB of layout per character, and lays out `<clipPath>` text while it builds the document."
  50000)

(defn check-expanded-size!
  "Fail the render if the svg, with every `<use>` and `<tref>` expanded, has more than [[max-expanded-elements]]
  elements or more than [[max-expanded-text-chars]] characters of text. Nested `<use>`s multiply, so a svg of a few
  hundred bytes can otherwise expand to billions of elements in Batik. Returns `[elements chars]`."
  [^SVGOMDocument svg-document]
  (let [sizes (volatile! {})
        size  (fn size [^Element el]
                (or (@sizes el)
                    (do
                      ;; seeded so a `<use>` cycle terminates; Batik refuses cycles itself
                      (vswap! sizes assoc el [0 0])
                      (let [tag       (.getLocalName el)
                            href      (when (contains? #{"use" "tref"} tag) (element-href el))
                            target    (when (some-> href (str/starts-with? "#"))
                                        (.getElementById svg-document (subs href 1)))
                            children  (.getChildNodes el)
                            [n chars] (reduce (fn [[n chars] i]
                                                (let [child (.item children i)]
                                                  (cond
                                                    (instance? Element child)
                                                    (let [[n' chars'] (size child)]
                                                      [(+ n n') (+ chars chars')])

                                                    ;; `<style>` text is cleared before the render
                                                    (and (instance? Text child) (not= "style" tag))
                                                    [n (+ chars (.getLength ^Text child))]

                                                    :else
                                                    [n chars])))
                                              (let [[n chars] (if target (size target) [0 0])]
                                                [(inc n) chars])
                                              (range (.getLength children)))]
                        (when (> n (long max-expanded-elements))
                          (throw (ex-info (i18n/tru "SVG expands to more than {0} elements" max-expanded-elements)
                                          {:type ::too-many-elements})))
                        (when (> chars (long max-expanded-text-chars))
                          (throw (ex-info (i18n/tru "SVG expands to more than {0} characters of text"
                                                    max-expanded-text-chars)
                                          {:type ::too-much-text})))
                        (vswap! sizes assoc el [n chars])
                        [n chars]))))]
    (size (.getDocumentElement svg-document))))

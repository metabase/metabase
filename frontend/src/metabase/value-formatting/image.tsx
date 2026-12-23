import type { ColumnSettings, ImageSize } from "metabase-types/api";

import { getUrlProtocol } from "./url";

export const DEFAULT_IMAGE_SIZE: ImageSize = "small";

const IMAGE_HEIGHTS_PX = {
  small: 30,
  medium: 75,
  large: 150,
} satisfies Record<ImageSize, number>;

/**
 * Returns the height in pixels of an image shown with `view_as: "image"`.
 * Unknown or missing sizes fall back to the default size.
 */
export function getImageHeightPx(imageSize: ImageSize | undefined): number {
  // Saved settings can hold any string, including Object.prototype keys
  return imageSize != null && Object.hasOwn(IMAGE_HEIGHTS_PX, imageSize)
    ? IMAGE_HEIGHTS_PX[imageSize]
    : IMAGE_HEIGHTS_PX[DEFAULT_IMAGE_SIZE];
}

/**
 * Returns whether `url` can be shown as an image, which needs an http(s) URL.
 */
export function hasImageUrlProtocol(url: string): boolean {
  const protocol = getUrlProtocol(url);
  return protocol === "http:" || protocol === "https:";
}

/**
 * Returns an image for an http(s) `value` with `view_as: "image"`, and the
 * value as text otherwise. The image is `imageHeightPx` tall, or the default
 * height when it is missing. The `image_size` setting is not read here, so
 * only the views that pass its height show it.
 */
export function formatImage(
  value: string,
  {
    jsx,
    rich,
    view_as = "auto",
    imageHeightPx = getImageHeightPx(DEFAULT_IMAGE_SIZE),
  }: ColumnSettings = {},
) {
  const url = String(value);
  if (jsx && rich && view_as === "image" && hasImageUrlProtocol(url)) {
    return <img src={url} style={{ height: imageHeightPx }} />;
  } else {
    return url;
  }
}

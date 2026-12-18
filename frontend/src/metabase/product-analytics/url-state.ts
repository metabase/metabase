import { b64url_to_utf8, utf8_to_b64url } from "metabase/utils/encoding";
import type { JsProductAnalysis } from "metabase-types/api";
import { isJsProductAnalysis } from "metabase-types/guards";

/* An analysis with unsaved changes lives in the URL hash as base64url JSON. */

export const encodeAnalysis = (analysis: JsProductAnalysis): string =>
  utf8_to_b64url(JSON.stringify(analysis));

/** `null` when the hash isn't an analysis, like an empty or hand-edited one. */
export const decodeAnalysis = (hash: string): JsProductAnalysis | null => {
  try {
    const decoded: unknown = JSON.parse(b64url_to_utf8(hash));
    return isJsProductAnalysis(decoded) ? decoded : null;
  } catch {
    return null;
  }
};

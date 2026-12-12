import type { QualityCheckId } from "./types";

export const QUALITY_CHECKS_ROUTE_PATH = "quality-checks";

const ROOT_URL = `/data-studio/${QUALITY_CHECKS_ROUTE_PATH}`;

/** `search` is a location's query string, including the leading `?`. */
export function qualityCheckList(search = "") {
  return `${ROOT_URL}${search}`;
}

/** `search` is a location's query string, including the leading `?`. */
export function qualityCheck(id: QualityCheckId, search = "") {
  return `${ROOT_URL}/${id}${search}`;
}

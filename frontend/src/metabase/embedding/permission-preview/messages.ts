import { isObject } from "metabase-types/guards";

const READY = "metabase.permission-preview.ready";
const TOKEN = "metabase.permission-preview.token";
const LOCATION = "metabase.permission-preview.location";

type PreviewFrameReadyMessage = { type: typeof READY };
type PreviewFrameTokenMessage = { type: typeof TOKEN; token: string };
type PreviewFrameLocationMessage = {
  type: typeof LOCATION;
  item: string;
};

export function createReadyMessage(): PreviewFrameReadyMessage {
  return { type: READY };
}

export function createTokenMessage(token: string): PreviewFrameTokenMessage {
  return { type: TOKEN, token };
}

export function createLocationMessage(
  item: string,
): PreviewFrameLocationMessage {
  return { type: LOCATION, item };
}

export function isReadyMessage(
  data: unknown,
): data is PreviewFrameReadyMessage {
  return isObject(data) && data.type === READY;
}

export function isTokenMessage(
  data: unknown,
): data is PreviewFrameTokenMessage {
  return (
    isObject(data) && data.type === TOKEN && typeof data.token === "string"
  );
}

export function isLocationMessage(
  data: unknown,
): data is PreviewFrameLocationMessage {
  return (
    isObject(data) && data.type === LOCATION && typeof data.item === "string"
  );
}

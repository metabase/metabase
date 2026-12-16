import type { CallLog } from "fetch-mock";

export type MockResponse<T> = T | ((call: CallLog) => T | Promise<T>);

export type MockRequestOpts = {
  name?: string;
  query?: Record<string, string>;
  body?: object;
  matchPartialBody?: boolean;
  matcherFunction?: (call: CallLog) => boolean;
  delay?: number;
  repeat?: number;
};

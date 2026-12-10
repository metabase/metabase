/** A host app that used the React embedding SDK with a React version below 19.2. */
export interface SdkOutdatedReactHost {
  id: number;
  /** `null` when the host app page URL has no hostname. */
  host: string | null;
  created_at: string;
  last_seen_at: string;
}

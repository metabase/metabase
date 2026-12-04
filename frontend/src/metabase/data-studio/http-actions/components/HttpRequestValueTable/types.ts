import type { HttpRequestUsage } from "metabase-types/api";

/** A secret or a variable, which the backend lists stored, or by a name that actions use and that isn't set. */
export type HttpRequestValueRow<Stored> = {
  /** The name: a stored name never matches a name that isn't set exactly. */
  id: string;
  name: string;
  usedBy: HttpRequestUsage[];
  /** Undefined for a name that isn't set. */
  stored: Stored | undefined;
  /** For a name that isn't set, a stored name that differs from it only in case. */
  caseClashName: string | undefined;
};

export type HttpRequestValueKind = "secret" | "env";

export type HttpRequestValueModal<Stored> =
  | { type: "create"; name: string }
  | { type: "edit"; stored: Stored }
  | { type: "delete"; stored: Stored };

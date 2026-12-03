type SdkInitStep =
  | "sso_discovery"
  | "jwt_acquisition"
  | "jwt_exchange"
  | "current_user"
  | "session_properties";

type SdkInitMark = `${SdkInitStep}_${"start" | "end"}`;

export type SdkInitMarks = Partial<Record<SdkInitMark, number>>;
/** How and where should we record the mark */
export type RecordSdkInitMark = (mark: SdkInitMark, timeMs: number) => void;

/** Wraps a function and records a mark at the start and end of the function */
export async function withSdkTimingMarks<T>(
  /** Callers can pass `undefined` to opt out of recording marks, for example during a token refresh. */
  recordMark: RecordSdkInitMark | undefined,
  step: SdkInitStep,
  run: () => PromiseLike<T>,
): Promise<T> {
  recordMark?.(`${step}_start`, performance.now());
  try {
    return await run();
  } finally {
    recordMark?.(`${step}_end`, performance.now());
  }
}

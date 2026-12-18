import { match } from "ts-pattern";

type HttpRequestValueKind = "secret" | "variable";

/** The names of `items`, secrets or variables, that this instance has set; undefined while they load. */
export function getSetNames(
  items: readonly { name: string; set: boolean }[] | undefined,
): ReadonlySet<string> | undefined {
  return items === undefined
    ? undefined
    : new Set(items.filter((item) => item.set).map(({ name }) => name));
}

/** The icon of a kind of value. */
export function getHttpRequestValueCopy(kind: HttpRequestValueKind) {
  return match(kind)
    .with("secret", () => ({
      icon: "lock" as const,
    }))
    .with("variable", () => ({
      icon: "variable" as const,
    }))
    .exhaustive();
}

import type { PreviewTarget } from "../components/types";

/** Who the page's URL names: `?user=<id>` or `?group=<id>`. Tenant users are users. */
export interface TargetLink {
  kind: PreviewTarget["kind"];
  id: number;
}

export function getTargetLink(params: URLSearchParams): TargetLink | null {
  const userId = parseId(params.get("user"));
  if (userId != null) {
    return { kind: "user", id: userId };
  }
  const groupId = parseId(params.get("group"));
  if (groupId != null) {
    return { kind: "group", id: groupId };
  }
  return null;
}

export function setTargetLink(params: URLSearchParams, target: PreviewTarget) {
  params.delete("user");
  params.delete("group");
  params.set(
    target.kind,
    String(target.kind === "user" ? target.user.id : target.group.id),
  );
}

const ATTRIBUTE_PREFIX = "attribute.";

/** The attribute values picked for a group's stand-in: `?attribute.<name>=<value>`. An empty value is no value. */
export function getAttributeValues(params: URLSearchParams) {
  return Object.fromEntries(
    Array.from(params)
      .filter(([key, value]) => key.startsWith(ATTRIBUTE_PREFIX) && value)
      .map(([key, value]) => [key.slice(ATTRIBUTE_PREFIX.length), value]),
  );
}

export function setAttributeValues(
  params: URLSearchParams,
  values: Record<string, string>,
) {
  Array.from(params.keys())
    .filter((key) => key.startsWith(ATTRIBUTE_PREFIX))
    .forEach((key) => params.delete(key));
  Object.entries(values).forEach(([name, value]) =>
    params.set(`${ATTRIBUTE_PREFIX}${name}`, value),
  );
}

function parseId(value: string | null) {
  return value != null && /^\d+$/.test(value) ? Number(value) : null;
}

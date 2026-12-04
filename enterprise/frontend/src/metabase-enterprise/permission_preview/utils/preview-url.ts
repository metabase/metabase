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

function parseId(value: string | null) {
  return value != null && /^\d+$/.test(value) ? Number(value) : null;
}

import type { RdeConnectionTicket } from "metabase-enterprise/api/rde";

export function getConnectionCallback(callback: string | null) {
  if (callback === null) {
    return { type: "desktop" } as const;
  }

  try {
    const url = new URL(callback);

    if (callback.startsWith("rde://")) {
      return { type: "desktop" } as const;
    }

    if (
      url.protocol === "http:" &&
      (url.hostname === "127.0.0.1" || url.hostname === "localhost") &&
      !url.username &&
      !url.password
    ) {
      return { type: "loopback", url } as const;
    }
  } catch {
    // A callback must be an absolute URL.
  }

  return { type: "invalid" } as const;
}

export function getConnectionLink(
  { site_url, ticket }: RdeConnectionTicket,
  state: string | null,
) {
  const stateParam = state ? `&state=${encodeURIComponent(state)}` : "";
  return `rde://connect?url=${encodeURIComponent(site_url)}&ticket=${encodeURIComponent(ticket)}${stateParam}`;
}

export function getLoopbackConnectionLink(
  callback: URL,
  { site_url, ticket }: RdeConnectionTicket,
  state: string | null,
) {
  const url = new URL(callback);
  url.searchParams.set("url", site_url);
  url.searchParams.set("ticket", ticket);
  if (state) {
    url.searchParams.set("state", state);
  } else {
    url.searchParams.delete("state");
  }
  return url.toString();
}

export function launchConnection(url: string) {
  window.location.assign(url);
}

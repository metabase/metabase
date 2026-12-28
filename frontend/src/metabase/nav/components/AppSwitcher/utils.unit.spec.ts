import { getAppSwitcherApps, getCurrentApp } from "./utils";

describe("getCurrentApp", () => {
  it.each([
    { pathname: "/", currentApp: "main" },
    { pathname: "/collection/1", currentApp: "main" },
    { pathname: "/admin", currentApp: "admin" },
    { pathname: "/admin/people", currentApp: "admin" },
    { pathname: "/data-studio", currentApp: "data-studio" },
    { pathname: "/data-studio/library", currentApp: "data-studio" },
    { pathname: "/monitor", currentApp: "monitor" },
    { pathname: "/monitor/tasks", currentApp: "monitor" },
    { pathname: "/embedding", currentApp: "embedding-hub" },
    { pathname: "/embedding/security", currentApp: "embedding-hub" },
  ])("identifies $currentApp for $pathname", ({ pathname, currentApp }) => {
    expect(getCurrentApp(pathname)).toBe(currentApp);
  });
});

describe("getAppSwitcherApps", () => {
  it("returns no applications when switching is unavailable", () => {
    expect(
      getAppSwitcherApps({
        canAccessAdminSettings: false,
        canAccessDataStudio: false,
        canAccessMonitor: false,
        canAccessEmbeddingHub: false,
      }),
    ).toEqual([]);
  });

  it("orders applications and their destinations consistently", () => {
    const apps = getAppSwitcherApps({
      canAccessAdminSettings: true,
      canAccessDataStudio: true,
      canAccessMonitor: true,
      canAccessEmbeddingHub: true,
    });

    expect(apps.map(({ id, url }) => ({ id, url }))).toEqual([
      { id: "main", url: "/" },
      { id: "admin", url: "/admin" },
      { id: "data-studio", url: "/data-studio" },
      { id: "monitor", url: "/monitor" },
      { id: "embedding-hub", url: "/embedding" },
    ]);
  });

  it("includes the main app alongside only the permitted applications", () => {
    const apps = getAppSwitcherApps({
      canAccessAdminSettings: false,
      canAccessDataStudio: true,
      canAccessMonitor: true,
      canAccessEmbeddingHub: false,
    });

    expect(apps.map((app) => app.id)).toEqual([
      "main",
      "data-studio",
      "monitor",
    ]);
  });

  it("gives the admin application a reason to be disabled in a worktree", () => {
    const apps = getAppSwitcherApps({
      canAccessAdminSettings: true,
      canAccessDataStudio: true,
      canAccessMonitor: false,
      canAccessEmbeddingHub: false,
      isDefaultWorktree: false,
    });

    expect(
      apps.map(({ id, disabledReason }) => ({
        id,
        isDisabled: disabledReason != null,
      })),
    ).toEqual([
      { id: "main", isDisabled: false },
      { id: "admin", isDisabled: true },
      { id: "data-studio", isDisabled: false },
    ]);
  });
});

import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupGroupTableAccessPoliciesEndpoint,
  setupGroupsEndpoint,
  setupPermissionDebugEndpoints,
  setupPreviewableUsersEndpoint,
  setupTenantEntpoints,
  setupUserEndpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  createLocationMessage,
  createReadyMessage,
  createTokenMessage,
} from "metabase/embedding/permission-preview/messages";
import { setBasename } from "metabase/utils/basename";
import { type Deferred, defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import type {
  ParameterTarget,
  PermissionDebugAnswer,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDatabase,
  createMockGroup,
  createMockTenant,
  createMockUser,
} from "metabase-types/api/mocks";

import { LOADER_DELAY_MS } from "./DelayedContent";
import {
  createAnswer,
  createSandbox,
  createTable,
} from "./ExplainAccess/fixtures";
import { PreviewAccessPage } from "./PreviewAccessPage";

const SESSION_URL = "path:/api/ee/permission_debug/preview/session";
const END_URL = "express:/api/ee/permission_debug/preview/session/:id";
const TEN_MINUTES_MS = 10 * 60 * 1000;
const STAND_IN_ID = 100;
const OWN_ORIGIN = window.location.origin;
const PAGE_PATH = "/admin/permissions/preview-access";

const USERS = [
  createMockUser({
    id: 2,
    common_name: "Sandy Sales",
    email: "sandy@example.com",
  }),
  createMockUser({
    id: 3,
    common_name: "Tina Tenant",
    email: "tina@example.com",
  }),
];

const ACME = createMockTenant({ id: 8, name: "Acme" });

const TENANT_USER = createMockUser({
  id: 7,
  common_name: "Terry Tenant",
  email: "terry@acme.example",
  tenant_id: ACME.id,
});

const GROUPS = [
  createMockGroup({
    id: 1,
    name: "All Users",
    magic_group_type: "all-internal-users",
  }),
  createMockGroup({ id: 4, name: "Sales", magic_group_type: null }),
];

interface SetupOpts {
  holdStart?: boolean;
  refusal?: { status: number; body: string };
  /** All Users alone has a security rule on `rating`, and can view a database routed by `slug` */
  hasAllUsersRules?: boolean;
  /** The user attributes the Sales group's row and column security reads */
  policyAttributes?: string[];
  initialRoute?: string;
  hasTenants?: boolean;
}

function setup({
  holdStart = false,
  refusal,
  hasAllUsersRules = false,
  policyAttributes = ["region"],
  initialRoute = PAGE_PATH,
  hasTenants = false,
}: SetupOpts = {}) {
  const tenantUsers = hasTenants ? [TENANT_USER] : [];
  setupUsersEndpoints(USERS, { tenantUsers });
  setupPreviewableUsersEndpoint({ internalUsers: USERS, tenantUsers });
  setupTenantEntpoints(hasTenants ? [ACME] : []);
  setupGroupsEndpoint(GROUPS);
  setupDatabasesEndpoints(
    hasAllUsersRules
      ? [createMockDatabase({ id: 5, router_user_attribute: "slug" })]
      : [],
  );
  const target: ParameterTarget = ["dimension", ["field", 1, null]];
  const createPolicy = (groupId: number, attributes: string[]) => ({
    id: groupId,
    group_id: groupId,
    table_id: 10,
    card_id: null,
    permission_id: null,
    attribute_remappings: Object.fromEntries(
      attributes.map((attribute) => [attribute, target]),
    ),
  });
  setupGroupTableAccessPoliciesEndpoint([
    createPolicy(4, policyAttributes),
    ...(hasAllUsersRules ? [createPolicy(1, ["rating"])] : []),
  ]);
  fetchMock.get("path:/api/ee/advanced-permissions/impersonation", []);
  fetchMock.get("express:/api/permissions/graph/group/:id", ({ url }) => ({
    revision: 1,
    groups:
      hasAllUsersRules && url.endsWith("/1")
        ? { 1: { 5: { "view-data": "unrestricted" } } }
        : {},
  }));

  let startHeld: Deferred<void> = defer<void>();
  let isStartHeld = holdStart;
  let previewCount = 0;
  fetchMock.post(SESSION_URL, async ({ options }) => {
    if (isStartHeld) {
      await startHeld.promise;
    }
    if (refusal) {
      return refusal;
    }
    previewCount += 1;
    const body: unknown = JSON.parse(String(options.body));
    return {
      id: previewCount,
      token: `mbpv_token-${previewCount}`,
      expires_at: new Date(Date.now() + TEN_MINUTES_MS).toISOString(),
      user_id:
        typeof body === "object" && body && "user_id" in body
          ? body.user_id
          : STAND_IN_ID,
    };
  });
  fetchMock.delete(END_URL, 204);

  const { unmount, router } = renderWithProviders(<PreviewAccessPage />, {
    storeInitialState: createMockState({
      settings: mockSettings({ "use-tenants": hasTenants }),
      currentUser: createMockUser({ is_superuser: true }),
    }),
    withRouter: true,
    initialRoute,
  });

  return {
    unmount,
    router: checkNotNull(router),
    releaseStart: () => startHeld.resolve(),
    holdNextStarts: () => {
      startHeld = defer<void>();
      isStartHeld = true;
    },
  };
}

/** A run check of a question over a table whose row and column security reads `region` */
function createRegionAnswer(opts: Partial<PermissionDebugAnswer> = {}) {
  return createAnswer({
    reasons: {
      tables: [
        createTable({
          sandboxes: [
            createSandbox({
              filters: [
                {
                  attribute: "region",
                  value: null,
                  column: "Orders.State",
                  "missing?": true,
                },
              ],
            }),
          ],
        }),
      ],
    },
    ...opts,
  });
}

async function getFrame(name: string) {
  const frame = await screen.findByTitle(`What ${name} sees`);

  if (!(frame instanceof HTMLIFrameElement)) {
    throw new Error("the preview is not in an iframe");
  }
  return frame;
}

function sendMessage(
  data: unknown,
  source: MessageEventSource | null,
  origin = OWN_ORIGIN,
) {
  act(() => {
    window.dispatchEvent(new MessageEvent("message", { data, origin, source }));
  });
}

function mockScreen({ isSmall = false }: { isSmall?: boolean } = {}) {
  let isSmallNow = isSmall;
  const listeners = new Set<() => void>();
  const query: MediaQueryList = {
    media: "",
    get matches() {
      return isSmallNow;
    },
    onchange: null,
    dispatchEvent: () => true,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: (
      _type: string,
      listener: EventListenerOrEventListenerObject,
    ) => {
      if (typeof listener === "function") {
        listeners.add(() => listener(new Event("change")));
      }
    },
    removeEventListener: () => {},
  };
  window.matchMedia = () => query;

  function setSmallScreen(isSmall: boolean) {
    isSmallNow = isSmall;
    act(() => listeners.forEach((listener) => listener()));
  }

  return { setSmallScreen };
}

function mockDarkMode() {
  window.matchMedia = (media: string) => ({
    media,
    matches: media === "(prefers-color-scheme: dark)",
    onchange: null,
    dispatchEvent: () => true,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: () => {},
    removeEventListener: () => {},
  });
}

/** Light mode, until the system switches to dark */
function mockSystemColorScheme() {
  let isDark = false;
  const listeners = new Set<() => void>();
  window.matchMedia = (media: string) => ({
    media,
    get matches() {
      return isDark && media === "(prefers-color-scheme: dark)";
    },
    onchange: null,
    dispatchEvent: () => true,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: (
      _type: string,
      listener: EventListenerOrEventListenerObject,
    ) => {
      if (typeof listener === "function") {
        listeners.add(() => listener(new Event("change")));
      }
    },
    removeEventListener: () => {},
  });

  function switchToDark() {
    isDark = true;
    act(() => listeners.forEach((listener) => listener()));
  }

  return { switchToDark };
}

/** The text color of the eye icon, the person's name and the Read-only badge */
function getToolbarTextColors(toolbar: HTMLElement) {
  return [
    within(toolbar).getByLabelText("eye icon"),
    within(toolbar).getByText("Sandy Sales"),
    within(toolbar).getByText("Read-only"),
  ].map(getInheritedColor);
}

/** The nearest inline color that isn't `inherit`, since jsdom doesn't inherit it */
function getInheritedColor(element: Element) {
  let current: Element | null = element;
  while (current instanceof HTMLElement || current instanceof SVGElement) {
    const { color } = current.style;
    if (color !== "" && color !== "inherit") {
      return color;
    }
    // eslint-disable-next-line testing-library/no-node-access -- the color is set on an ancestor, which no Testing Library query reaches
    current = current.parentElement;
  }
  return null;
}

function startedBodies() {
  return fetchMock.callHistory
    .calls(SESSION_URL, { method: "POST" })
    .map((call) => call.options.body);
}

function endedPreviews() {
  return fetchMock.callHistory
    .calls(END_URL, { method: "DELETE" })
    .map((call) => new URL(call.url).pathname);
}

describe("PreviewAccessPage", () => {
  it("asks for a pick, then starts the picked user's preview and adds the frame only once it started", async () => {
    const { releaseStart } = setup({ holdStart: true });
    expect(
      await screen.findByText(
        "Select a user or group to see what they can open",
      ),
    ).toBeInTheDocument();
    expect(startedBodies()).toEqual([]);

    await userEvent.click(await screen.findByText("Sandy Sales"));

    await waitFor(() =>
      expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]),
    );
    const toolbar = await screen.findByRole("status", {
      name: "Previewing as",
    });
    expect(toolbar).toHaveTextContent("Previewing as Sandy Sales");
    expect(await screen.findByText("Loading…")).toBeVisible();
    expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();

    releaseStart();

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/collection/all",
    );
    expect(screen.queryByText("Loading…")).not.toBeInTheDocument();
    expect(
      screen.getByRole("status", { name: "Previewing as" }),
    ).toHaveTextContent("Previewing as Sandy Sales");

    await userEvent.click(
      screen.getByRole("button", { name: "Explain access" }),
    );

    expect(
      await screen.findByText(
        "Open a question, dashboard or collection to see why they can or can't open it.",
      ),
    ).toBeInTheDocument();
  });

  it("leaves 8px between the group info button's icon and its text, as core's permission options do", async () => {
    setup();
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));
    await getFrame("Sales");

    expect(
      screen.getByRole("button", { name: "How it works: group preview" }),
    ).toHaveStyle({ gap: "var(--mantine-spacing-sm)" });
  });

  it("previews a picked group as its stand-in member, and keeps that preview until another row is picked", async () => {
    setup();
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));

    await userEvent.click(await screen.findByText("Sales"));

    await getFrame("Sales");
    expect(startedBodies()).toEqual([JSON.stringify({ group_id: 4 })]);
    expect(
      screen.getByRole("status", { name: "Previewing as" }),
    ).toHaveTextContent("Previewing as a member of Sales");
    await userEvent.hover(
      screen.getByRole("button", { name: "How it works: group preview" }),
    );
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "A stand-in, not a real userIn this group and All internal users only. Where a rule reads an attribute, it uses the value you pick.Real members may see more through their other groups.",
    );

    await userEvent.click(screen.getByRole("tab", { name: "Users" }));
    expect(await getFrame("Sales")).toBeInTheDocument();
    await userEvent.click(await screen.findByText("Sandy Sales"));

    expect(await getFrame("Sandy Sales")).toBeInTheDocument();
    expect(endedPreviews()).toEqual([
      "/api/ee/permission_debug/preview/session/1",
    ]);
  });

  it("restarts a group's preview with a picked attribute value on the open item, and drops the value when another row is picked", async () => {
    setupPermissionDebugEndpoints({
      "card/read": createAnswer(),
      "card/query": createRegionAnswer(),
      "card/download-data": createAnswer(),
    });
    setup();
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));
    const frame = await getFrame("Sales");
    sendMessage(createLocationMessage("question/13"), frame.contentWindow);

    await userEvent.click(
      await screen.findByRole("button", { name: "region: No value" }),
    );
    await userEvent.type(
      await screen.findByLabelText("region"),
      "north{Enter}",
    );

    await waitFor(() =>
      expect(startedBodies()).toEqual([
        JSON.stringify({ group_id: 4 }),
        JSON.stringify({ group_id: 4, attributes: { region: "north" } }),
      ]),
    );
    await waitFor(() =>
      expect(screen.getByTitle("What Sales sees")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/question/13",
      ),
    );
    expect(
      screen.getByRole("button", { name: "region: north" }),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByText("All Users"));
    await userEvent.click(screen.getByText("Sales"));

    expect(
      await screen.findByRole("button", { name: "region: No value" }),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(startedBodies().at(-1)).toBe(JSON.stringify({ group_id: 4 })),
    );
  });

  it("keeps a group's preview running when Apply leaves an attribute value as it was", async () => {
    setup();
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));
    await getFrame("Sales");

    await userEvent.click(
      await screen.findByRole("button", { name: "region: No value" }),
    );
    await userEvent.click(await screen.findByRole("button", { name: "Apply" }));
    await userEvent.click(
      screen.getByRole("button", { name: "region: No value" }),
    );
    await userEvent.type(
      await screen.findByLabelText("region"),
      "north{Enter}",
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "region: north" }),
    );
    await userEvent.click(await screen.findByRole("button", { name: "Apply" }));
    await userEvent.click(
      screen.getByRole("button", { name: "region: north" }),
    );
    const input = await screen.findByLabelText("region");
    await userEvent.clear(input);
    await userEvent.type(input, "south{Enter}");

    await waitFor(() =>
      expect(startedBodies()).toEqual([
        JSON.stringify({ group_id: 4 }),
        JSON.stringify({ group_id: 4, attributes: { region: "north" } }),
        JSON.stringify({ group_id: 4, attributes: { region: "south" } }),
      ]),
    );
  });

  it("also shows chips for the rules of All Users, which the group's stand-in is in too", async () => {
    setup({ hasAllUsersRules: true });
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));

    expect(
      await screen.findByRole("button", { name: "rating: No value" }),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: "slug: No value" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "region: No value" }),
    ).toBeInTheDocument();
  });

  it("reloads the explanation without the old answer when picking a value restarts a group's preview", async () => {
    setupCardEndpoints(createMockCard({ id: 13, name: "Orders by region" }));
    setupPermissionDebugEndpoints({
      "card/read": createAnswer(),
      "card/query": createRegionAnswer({ decision: "denied" }),
      "card/download-data": createAnswer(),
    });
    const { holdNextStarts, releaseStart } = setup();
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));
    const frame = await getFrame("Sales");
    sendMessage(createLocationMessage("question/13"), frame.contentWindow);
    await userEvent.click(
      screen.getByRole("button", { name: "Explain access" }),
    );
    expect(
      await screen.findByText(
        "A member of Sales can open this question but can't see its results.",
      ),
    ).toBeInTheDocument();

    const secondAnswer = defer<PermissionDebugAnswer>();
    fetchMock.modifyRoute("permission-debug-card/query", {
      response: secondAnswer.promise,
    });
    holdNextStarts();
    await userEvent.click(
      await screen.findByRole("button", { name: "region: No value" }),
    );
    await userEvent.type(
      await screen.findByLabelText("region"),
      "north{Enter}",
    );

    await waitFor(() =>
      expect(
        screen.queryByText(/can't see its results/),
      ).not.toBeInTheDocument(),
    );
    releaseStart();
    // The stand-in's id is the same, so the preview's id says whose values apply
    await waitFor(() =>
      expect(
        fetchMock.callHistory
          .calls("path:/api/ee/permission_debug", {
            query: { action_type: "card/query" },
          })
          .map(({ url }) => new URL(url).searchParams.get("preview_id")),
      ).toEqual(["1", "2"]),
    );
    expect(screen.queryByText(/can't see its results/)).not.toBeInTheDocument();
    secondAnswer.resolve(createAnswer());

    expect(
      await screen.findByText("A member of Sales can see this question."),
    ).toBeInTheDocument();
  });

  it("keeps the toolbar naming the new person, with Explain access enabled, while the switch's start is pending", async () => {
    const { holdNextStarts, releaseStart } = setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");

    holdNextStarts();
    await userEvent.click(screen.getByText("Tina Tenant"));

    expect(
      screen.getByRole("status", { name: "Previewing as" }),
    ).toHaveTextContent("Previewing as Tina Tenant");
    expect(
      screen.getByRole("button", { name: "Explain access" }),
    ).toBeEnabled();
    releaseStart();
    await getFrame("Tina Tenant");
  });

  it("resets the explanation to the cards view when a different person is selected", async () => {
    setupCardEndpoints(createMockCard({ id: 13, name: "Orders by region" }));
    setupPermissionDebugEndpoints({
      "card/read": createAnswer(),
      "card/query": createAnswer({ reasons: { tables: [createTable()] } }),
      "card/download-data": createAnswer(),
    });
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    const frame = await getFrame("Sandy Sales");
    sendMessage(createLocationMessage("question/13"), frame.contentWindow);
    await userEvent.click(
      screen.getByRole("button", { name: "Explain access" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Orders: Query builder only" }),
    );
    expect(screen.getByRole("button", { name: /Back$/ })).toBeInTheDocument();

    await userEvent.click(screen.getByText("Tina Tenant"));

    expect(
      await screen.findByText("Tina Tenant can see this question."),
    ).toBeVisible();
    expect(
      screen.queryByRole("button", { name: /Back$/ }),
    ).not.toBeInTheDocument();
  });

  it("shows every attribute chip with a question open, even one its rules don't read", async () => {
    setupCardEndpoints(createMockCard({ id: 13, name: "Orders by region" }));
    setupPermissionDebugEndpoints({
      "card/read": createAnswer(),
      "card/query": createRegionAnswer(),
      "card/download-data": createAnswer(),
    });
    setup({ policyAttributes: ["region", "plan"] });
    await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
    await userEvent.click(await screen.findByText("Sales"));
    const frame = await getFrame("Sales");
    sendMessage(createLocationMessage("question/13"), frame.contentWindow);
    await userEvent.click(
      screen.getByRole("button", { name: "Explain access" }),
    );
    // The question's check has answered that its rules read only region
    expect(
      await screen.findByText("A member of Sales can see this question."),
    ).toBeInTheDocument();

    expect(
      screen.getByRole("button", { name: "region: No value" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "plan: No value" }),
    ).toBeInTheDocument();
  });

  it("keeps what was typed when it leads nowhere, and leaves the error to the frame", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");

    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(
      screen.getByLabelText("Address"),
      "/admin/settings{Enter}",
    );

    const frame = await getFrame("Sandy Sales");
    expect(frame).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/not-found",
    );
    sendMessage(createLocationMessage("not-found"), frame.contentWindow);

    expect(screen.getByLabelText("Address")).toHaveValue("/admin/settings");
    expect(screen.getByLabelText("Address")).toBeValid();
  });

  it("goes back to All collections with the home button", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");
    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(
      screen.getByLabelText("Address"),
      "/dashboard/3{Enter}",
    );
    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/dashboard/3",
    );

    await userEvent.click(
      screen.getByRole("button", { name: "Back to all collections" }),
    );

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/collection/all",
    );
    expect(screen.getByLabelText("Address")).toHaveValue("/");
  });

  it("goes back to All collections when the address box is emptied and Enter is pressed", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");
    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(
      screen.getByLabelText("Address"),
      "/dashboard/3{Enter}",
    );
    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/dashboard/3",
    );

    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(screen.getByLabelText("Address"), "{Enter}");

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/collection/all",
    );
  });

  describe("the toolbar's colors", () => {
    const lightModeMatchMedia = window.matchMedia;

    afterEach(() => {
      window.matchMedia = lightModeMatchMedia;
    });

    it("is the pale warning yellow with the usual dark text in light mode", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");

      const toolbar = screen.getByRole("status", { name: "Previewing as" });
      expect(toolbar).toHaveStyle({
        background:
          "var(--mantine-color-background_surface-warning-strong-filled)",
      });
      expect(getToolbarTextColors(toolbar)).toEqual([
        "var(--mantine-color-text-primary-text)",
        "var(--mantine-color-text-primary-text)",
        "var(--mantine-color-text-primary-text)",
      ]);
    });

    it("stays the bright yellow, with the inverse dark text, in dark mode", async () => {
      mockDarkMode();
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");

      const toolbar = screen.getByRole("status", { name: "Previewing as" });
      expect(toolbar).toHaveStyle({
        background: "var(--mantine-color-feedback-warning-filled)",
      });
      expect(getToolbarTextColors(toolbar)).toEqual([
        "var(--mantine-color-text-primary-inverse-text)",
        "var(--mantine-color-text-primary-inverse-text)",
        "var(--mantine-color-text-primary-inverse-text)",
      ]);
    });
  });

  it("shows the server's message, and no toolbar, frame or loading overlay, when it refuses to start a preview", async () => {
    setup({
      refusal: {
        status: 400,
        body: "Only active users who aren't admins can be previewed.",
      },
    });

    await userEvent.click(await screen.findByText("Sandy Sales"));

    expect(
      await screen.findByText(
        "Only active users who aren't admins can be previewed.",
      ),
    ).toBeVisible();
    expect(
      screen.queryByRole("status", { name: "Previewing as" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
    expect(screen.queryByText(/^Loading/)).not.toBeInTheDocument();
  });

  describe("when the preview's time runs out", () => {
    afterEach(() => {
      jest.useRealTimers();
    });

    it("spaces the ended state as core's empty state: the sentence 4px under the icon, the button 16px below it", async () => {
      jest.useFakeTimers({ advanceTimers: true });
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");

      act(() => {
        jest.advanceTimersByTime(TEN_MINUTES_MS);
      });

      expect(
        await screen.findByText(
          "Your preview ended. A preview lasts 10 minutes from when it starts, however many questions or dashboards you open.",
        ),
      ).toHaveStyle({ marginTop: "var(--mantine-spacing-xxs)" });
      expect(screen.getByRole("button", { name: "Preview again" })).toHaveStyle(
        { marginTop: "var(--mantine-spacing-lg)" },
      );
    });

    it("closes Explain access and disables its button until the preview starts again", async () => {
      jest.useFakeTimers({ advanceTimers: true });
      setupCollectionByIdEndpoint({
        collections: [createMockCollection({ id: 5 })],
      });
      setupPermissionDebugEndpoints({ "collection/read": createAnswer() });
      setup({ initialRoute: `${PAGE_PATH}?group=4&item=collection/5` });
      await getFrame("Sales");
      await userEvent.click(
        screen.getByRole("button", { name: "Explain access" }),
      );
      expect(
        await screen.findByRole("heading", { name: "Explain access" }),
      ).toBeInTheDocument();

      act(() => {
        jest.advanceTimersByTime(TEN_MINUTES_MS);
      });

      const previewAgain = await screen.findByRole("button", {
        name: "Preview again",
      });
      expect(
        screen.queryByRole("heading", { name: "Explain access" }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Explain access" }),
      ).toBeDisabled();

      await userEvent.click(previewAgain);

      await waitFor(() =>
        expect(
          screen.getByRole("button", { name: "Explain access" }),
        ).toBeEnabled(),
      );
      expect(
        screen.queryByRole("heading", { name: "Explain access" }),
      ).not.toBeInTheDocument();
    });

    it("removes the frame, and previews the same person at the same question again", async () => {
      jest.useFakeTimers({ advanceTimers: true });
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");
      sendMessage(createLocationMessage("question/12"), frame.contentWindow);

      act(() => {
        jest.advanceTimersByTime(TEN_MINUTES_MS);
      });

      expect(
        await screen.findByText(
          "Your preview ended. A preview lasts 10 minutes from when it starts, however many questions or dashboards you open.",
        ),
      ).toBeInTheDocument();
      expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
      expect(screen.queryByText(/^Loading/)).not.toBeInTheDocument();

      await userEvent.click(
        screen.getByRole("button", { name: "Preview again" }),
      );

      expect(await getFrame("Sandy Sales")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/question/12",
      );
      expect(startedBodies()).toEqual([
        JSON.stringify({ user_id: 2 }),
        JSON.stringify({ user_id: 2 }),
      ]);
      expect(
        screen.queryByText(
          "Your preview ended. A preview lasts 10 minutes from when it starts, however many questions or dashboards you open.",
        ),
      ).not.toBeInTheDocument();
    });
  });

  describe("the person's token", () => {
    const lightModeMatchMedia = window.matchMedia;

    afterEach(() => {
      window.matchMedia = lightModeMatchMedia;
    });

    it("goes to the frame that asks for it, at this origin, and not to another window or origin", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");
      const postMessage = jest.fn<void, [unknown, unknown?]>();
      // An iframe that is in the document has a window.
      frame.contentWindow!.postMessage = postMessage;

      sendMessage(createReadyMessage(), window);
      sendMessage(
        createReadyMessage(),
        frame.contentWindow,
        "https://evil.example",
      );
      expect(postMessage).not.toHaveBeenCalled();

      sendMessage(createReadyMessage(), frame.contentWindow);

      expect(postMessage).toHaveBeenCalledTimes(1);
      expect(postMessage).toHaveBeenCalledWith(
        createTokenMessage("mbpv_token-1", "light"),
        OWN_ORIGIN,
      );
    });

    it("goes again, with the dark theme, to a new frame on the same item when the admin switches to dark mode", async () => {
      const { switchToDark } = mockSystemColorScheme();
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const lightFrame = await getFrame("Sandy Sales");
      sendMessage(
        createLocationMessage("dashboard/3"),
        lightFrame.contentWindow,
      );

      switchToDark();

      const darkFrame = await getFrame("Sandy Sales");
      expect(darkFrame).not.toBe(lightFrame);
      expect(darkFrame).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/dashboard/3",
      );
      const postMessage = jest.fn<void, [unknown, unknown?]>();
      // An iframe that is in the document has a window.
      darkFrame.contentWindow!.postMessage = postMessage;
      sendMessage(createReadyMessage(), darkFrame.contentWindow);
      expect(postMessage).toHaveBeenCalledWith(
        createTokenMessage("mbpv_token-1", "dark"),
        OWN_ORIGIN,
      );
      expect(startedBodies()).toHaveLength(1);
    });
  });

  describe("the loader's delay", () => {
    const lightModeMatchMedia = window.matchMedia;

    afterEach(() => {
      jest.useRealTimers();
      window.matchMedia = lightModeMatchMedia;
    });

    it("shows no 'Loading…' for the first 100ms after a pick", async () => {
      jest.useFakeTimers();
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      const { releaseStart } = setup({ holdStart: true });

      await user.click(await screen.findByText("Sandy Sales"));
      expect(screen.queryByText("Loading…")).not.toBeInTheDocument();

      act(() => jest.advanceTimersByTime(LOADER_DELAY_MS - 1));
      expect(screen.queryByText("Loading…")).not.toBeInTheDocument();

      act(() => jest.advanceTimersByTime(1));
      expect(screen.getByText("Loading…")).toBeInTheDocument();
      releaseStart();
      await getFrame("Sandy Sales");
    });

    it("keeps the loader showing when a start slower than 100ms finishes", async () => {
      jest.useFakeTimers();
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      const { releaseStart } = setup({ holdStart: true });
      await user.click(await screen.findByText("Sandy Sales"));
      act(() => jest.advanceTimersByTime(LOADER_DELAY_MS));
      expect(screen.getByText("Loading…")).toBeInTheDocument();

      releaseStart();
      await getFrame("Sandy Sales");

      expect(
        screen.getByText("Loading Sandy Sales's view…"),
      ).toBeInTheDocument();
    });

    it("waits 100ms again before the loader of the frame that a switch to dark mode loads", async () => {
      const { switchToDark } = mockSystemColorScheme();
      jest.useFakeTimers();
      const user = userEvent.setup({
        advanceTimers: jest.advanceTimersByTime,
      });
      setup();
      await user.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      expect(
        await screen.findByText("Loading Sandy Sales's view…"),
      ).toBeInTheDocument();

      switchToDark();
      expect(
        screen.queryByText("Loading Sandy Sales's view…"),
      ).not.toBeInTheDocument();

      act(() => jest.advanceTimersByTime(LOADER_DELAY_MS - 1));
      expect(
        screen.queryByText("Loading Sandy Sales's view…"),
      ).not.toBeInTheDocument();

      act(() => jest.advanceTimersByTime(1));
      expect(
        screen.getByText("Loading Sandy Sales's view…"),
      ).toBeInTheDocument();
    });
  });

  describe("picking someone else", () => {
    it("ends the preview it replaces and opens what the frame moved to as the new person", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");

      sendMessage(createLocationMessage("question/13"), frame.contentWindow);
      await waitFor(() =>
        expect(screen.getByLabelText("Address")).toHaveValue("/question/13"),
      );
      await userEvent.click(screen.getByText("Tina Tenant"));

      expect(await getFrame("Tina Tenant")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/question/13",
      );
      expect(
        screen.queryByTitle("What Sandy Sales sees"),
      ).not.toBeInTheDocument();
      expect(startedBodies()).toEqual([
        JSON.stringify({ user_id: 2 }),
        JSON.stringify({ user_id: 3 }),
      ]);
      expect(endedPreviews()).toEqual([
        "/api/ee/permission_debug/preview/session/1",
      ]);
    });

    it("ends a preview that finishes starting after someone else was picked", async () => {
      const { releaseStart } = setup({ holdStart: true });
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await waitFor(() => expect(startedBodies()).toHaveLength(1));
      await userEvent.click(screen.getByText("Tina Tenant"));
      await waitFor(() => expect(startedBodies()).toHaveLength(2));

      releaseStart();

      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );
      expect(await getFrame("Tina Tenant")).toBeInTheDocument();
      expect(
        screen.queryByTitle("What Sandy Sales sees"),
      ).not.toBeInTheDocument();
    });
  });

  it("opens the question whose link is pasted in the box", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");

    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(
      screen.getByLabelText("Address"),
      "http://localhost/question/7-people{Enter}",
    );

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/question/7",
    );
  });

  describe("on a small screen", () => {
    const bigScreenMatchMedia = window.matchMedia;

    afterEach(() => {
      window.matchMedia = bigScreenMatchMedia;
    });

    it("shows only the message, with the eye icon, between the Permissions tabs, where the list and the preview would be", async () => {
      mockScreen({ isSmall: true });
      setup();

      expect(
        await screen.findByText("Use a bigger screen to preview access"),
      ).toBeVisible();
      expect(screen.getByLabelText("eye icon")).toBeVisible();
      expect(screen.getByText("Data")).toBeVisible();
      expect(screen.getByText("Collections")).toBeVisible();
      expect(screen.queryByText("Sandy Sales")).not.toBeInTheDocument();
      expect(
        screen.queryByText("Select a user or group to see what they can open"),
      ).not.toBeInTheDocument();
      expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
      expect(startedBodies()).toEqual([]);
    });

    it("guard: shows the list and the preview, and no bigger-screen message, on a large screen", async () => {
      mockScreen();
      setup();

      await userEvent.click(await screen.findByText("Sandy Sales"));

      expect(await getFrame("Sandy Sales")).toBeInTheDocument();
      expect(
        screen.queryByText("Use a bigger screen to preview access"),
      ).not.toBeInTheDocument();
    });

    it("ends a running preview the way leaving the page does, and shows the message instead of the frame", async () => {
      const { setSmallScreen } = mockScreen();
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      expect(endedPreviews()).toEqual([]);

      setSmallScreen(true);

      expect(
        await screen.findByText("Use a bigger screen to preview access"),
      ).toBeVisible();
      expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );

      fireEvent(window, new Event("pagehide"));
      expect(endedPreviews()).toHaveLength(1);
    });
  });

  describe("the page's URL", () => {
    it("starts the preview of the user it names", async () => {
      setup({ initialRoute: `${PAGE_PATH}?user=2` });

      expect(
        await screen.findByRole("status", { name: "Previewing as" }),
      ).toHaveTextContent("Previewing as Sandy Sales");
      await getFrame("Sandy Sales");
      expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]);
    });

    it("starts the preview of the group it names, with the list on its groups", async () => {
      setup({ initialRoute: `${PAGE_PATH}?group=4` });

      await getFrame("Sales");
      expect(startedBodies()).toEqual([JSON.stringify({ group_id: 4 })]);
      expect(screen.getByRole("tab", { name: "Groups" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
    });

    it("starts the preview of the tenant user it names, with the list on tenant users and them selected", async () => {
      setup({ hasTenants: true, initialRoute: `${PAGE_PATH}?user=7` });

      await getFrame("Terry Tenant");
      expect(startedBodies()).toEqual([JSON.stringify({ user_id: 7 })]);
      expect(screen.getByRole("tab", { name: "Tenant users" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(
        await within(screen.getByRole("complementary")).findByRole("button", {
          name: "Terry Tenant",
        }),
      ).toHaveAttribute("aria-current", "true");
    });

    it("starts a group's preview with the attribute values it names, in a single start", async () => {
      setup({ initialRoute: `${PAGE_PATH}?group=4&attribute.region=north` });

      await getFrame("Sales");
      expect(
        await screen.findByRole("button", { name: "region: north" }),
      ).toBeInTheDocument();
      expect(startedBodies()).toEqual([
        JSON.stringify({ group_id: 4, attributes: { region: "north" } }),
      ]);
    });

    it("starts a group's preview with no value for an attribute it names empty", async () => {
      setup({ initialRoute: `${PAGE_PATH}?group=4&attribute.region=` });

      await getFrame("Sales");
      expect(
        await screen.findByRole("button", { name: "region: No value" }),
      ).toBeInTheDocument();
      expect(startedBodies()).toEqual([JSON.stringify({ group_id: 4 })]);
    });

    it("guard: starts a user's preview as the user, without the attribute values it names", async () => {
      setup({ initialRoute: `${PAGE_PATH}?user=2&attribute.region=north` });

      await getFrame("Sandy Sales");
      expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]);
    });

    it("names a picked attribute value, and drops it when another row is picked", async () => {
      const { router } = setup({ initialRoute: `${PAGE_PATH}?group=4` });
      await getFrame("Sales");

      await userEvent.click(
        await screen.findByRole("button", { name: "region: No value" }),
      );
      await userEvent.type(
        await screen.findByLabelText("region"),
        "north{Enter}",
      );
      expect(router.location.search).toBe("?group=4&attribute.region=north");

      await userEvent.click(screen.getByText("All Users"));
      expect(router.location.search).toBe("?group=1");
    });

    it("names the user or group picked, and only that one", async () => {
      const { router } = setup();

      await userEvent.click(await screen.findByText("Sandy Sales"));
      expect(router.location.search).toBe("?user=2");

      await userEvent.click(screen.getByRole("tab", { name: "Groups" }));
      await userEvent.click(await screen.findByText("Sales"));
      expect(router.location.search).toBe("?group=4");
    });

    it.each([
      [
        "a user who doesn't exist",
        "user=99",
        "path:/api/user/99",
        "Sandy Sales",
      ],
      [
        "an admin, who can't be previewed",
        "user=5",
        "path:/api/user/5",
        "Sandy Sales",
      ],
      ["a deactivated user", "user=6", "path:/api/user/6", "Sandy Sales"],
      [
        "a group that doesn't exist",
        "group=99",
        "path:/api/permissions/group",
        "Sales",
      ],
      [
        "the Administrators group",
        "group=2",
        "path:/api/permissions/group",
        "Sales",
      ],
      ["a tenant group", "group=3", "path:/api/permissions/group", "Sales"],
    ])(
      "asks for a pick, and starts nothing, when it names %s",
      async (_case, search, lookupUrl, listedName) => {
        fetchMock.get("path:/api/user/99", 404);
        setupUserEndpoints(createMockUser({ id: 5, is_superuser: true }));
        setupUserEndpoints(createMockUser({ id: 6, is_active: false }));
        setupGroupsEndpoint([
          ...GROUPS,
          createMockGroup({
            id: 2,
            name: "Administrators",
            magic_group_type: "admin",
          }),
          createMockGroup({ id: 3, name: "Acme staff", is_tenant_group: true }),
        ]);
        setup({ initialRoute: `${PAGE_PATH}?${search}` });

        await waitFor(() =>
          expect(fetchMock.callHistory.calls(lookupUrl)).not.toEqual([]),
        );
        expect(await screen.findByText(listedName)).toBeInTheDocument();
        expect(
          screen.getByText("Select a user or group to see what they can open"),
        ).toBeInTheDocument();
        expect(startedBodies()).toEqual([]);
      },
    );

    it("opens the item it names", async () => {
      setup({ initialRoute: `${PAGE_PATH}?user=2&item=dashboard/3` });

      expect(await getFrame("Sandy Sales")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/dashboard/3",
      );
      expect(screen.getByLabelText("Address")).toHaveValue("/dashboard/3");
    });

    it("names the item the frame moved to, and keeps it when another row is picked", async () => {
      const { router } = setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");

      sendMessage(createLocationMessage("question/13"), frame.contentWindow);
      expect(router.location.search).toBe("?user=2&item=question%2F13");

      await userEvent.click(screen.getByText("Tina Tenant"));
      expect(router.location.search).toBe("?item=question%2F13&user=3");
    });

    it("shows the frame's loading state, never the empty state, while it looks up the user it names", async () => {
      const userResponse = defer<User>();
      fetchMock.get("path:/api/user/2", userResponse.promise);
      setup({ initialRoute: `${PAGE_PATH}?user=2` });

      expect(await screen.findByText("Loading…")).toBeInTheDocument();
      expect(
        screen.queryByText("Select a user or group to see what they can open"),
      ).not.toBeInTheDocument();

      userResponse.resolve(USERS[0]);
      await getFrame("Sandy Sales");
      expect(
        screen.queryByText("Select a user or group to see what they can open"),
      ).not.toBeInTheDocument();
    });

    it("guard: opens All collections when the item it names isn't one the frame can open", async () => {
      setup({ initialRoute: `${PAGE_PATH}?user=2&item=admin/settings` });

      expect(await getFrame("Sandy Sales")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/collection/all",
      );
    });
  });

  describe("leaving, reloading and closing the tab", () => {
    it("ends the preview when the admin leaves the page", async () => {
      const { unmount } = setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      expect(endedPreviews()).toEqual([]);

      unmount();

      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );
    });

    it("ends the preview with a request that outlives the page when the tab is reloaded or closed, under the instance's subpath", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      const subpathEndUrl =
        "express:/metabase/api/ee/permission_debug/preview/session/:id";
      fetchMock.delete(subpathEndUrl, 204);
      setBasename("/metabase");

      fireEvent(window, new Event("pagehide"));
      setBasename("");

      const calls = fetchMock.callHistory.calls(subpathEndUrl, {
        method: "DELETE",
      });
      expect(calls.map((call) => new URL(call.url).pathname)).toEqual([
        "/metabase/api/ee/permission_debug/preview/session/1",
      ]);
      expect(calls[0].options.keepalive).toBe(true);
    });

    it("starts the preview again when the browser's Back button restores the page", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");

      fireEvent(window, new Event("pagehide"));
      fireEvent(
        window,
        Object.assign(new Event("pageshow"), { persisted: true }),
      );

      await waitFor(() =>
        expect(startedBodies()).toEqual([
          JSON.stringify({ user_id: 2 }),
          JSON.stringify({ user_id: 2 }),
        ]),
      );
    });
  });
});

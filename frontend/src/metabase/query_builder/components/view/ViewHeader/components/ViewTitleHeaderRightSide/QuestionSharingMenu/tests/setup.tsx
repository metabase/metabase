import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupNotificationChannelsEndpoints,
  setupPublicLinkRefusalEndpoint,
  setupUserRecipientsEndpoint,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { setupWebhookChannelsEndpoint } from "__support__/server-mocks/channel";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { useSelector } from "metabase/redux";
import { checkNotNull } from "metabase/utils/types";
import Question from "metabase-lib/v1/Question";
import type {
  Card,
  Notification,
  PublicLinkRefusalResponse,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { QuestionSharingMenu } from "../QuestionSharingMenu";

const FakeSidebar = () => {
  const sidebar = useSelector((state) => state.dashboard.sidebar);

  if (sidebar.name) {
    return <div data-testid="fake-sidebar">Sidebar: {sidebar.name}</div>;
  }

  return null;
};

type SettingsProps = {
  isEmbeddingEnabled?: boolean;
  isPublicSharingEnabled?: boolean;
  isEmailSetup?: boolean;
  isSlackSetup?: boolean;
  isAdmin?: boolean;
  canManageSubscriptions?: boolean;
  isEnterprise?: boolean;
  card?: Card;
};

const setupState = ({
  isEmbeddingEnabled = false,
  isPublicSharingEnabled = false,
  isEmailSetup = false,
  isSlackSetup = false,
  isAdmin = false,
  canManageSubscriptions = false,
  isEnterprise = false,
  card,
}: SettingsProps) => {
  const tokenFeatures = createMockTokenFeatures({
    advanced_permissions: isEnterprise,
    dashboard_subscription_filters: isEnterprise,
    audit_app: isEnterprise,
  });

  setupNotificationChannelsEndpoints({
    slack: { configured: isSlackSetup },
    email: { configured: isEmailSetup },
  });

  const settingValues = createMockSettings({
    "token-features": tokenFeatures,
    "enable-public-sharing": isPublicSharingEnabled,
    "enable-embedding-modular": isEmbeddingEnabled,
    "email-configured?": isEmailSetup,
    "slack-token-valid?": isSlackSetup,
  });

  const user = createMockUser({
    is_superuser: isAdmin,
  });

  return createMockState({
    settings: mockSettings(settingValues),
    // Unjustified type cast. FIXME
    currentUser: {
      ...user,
      permissions: {
        can_access_subscription: canManageSubscriptions,
      },
      qb: {
        card,
      },
    } as User,
  });
};

export async function setupQuestionSharingMenu({
  isPublicSharingEnabled = false,
  isEmbeddingEnabled = false,
  isEmailSetup = false,
  isSlackSetup = false,
  isAdmin = false,
  canManageSubscriptions = false,
  isEnterprise = false,
  hasPublicLink = false,
  question: questionOverrides = {},
  alerts = [],
  publicLinkRefusal,
}: {
  question?: Partial<Card>;
  hasPublicLink?: boolean;
  alerts?: Notification[];
  publicLinkRefusal?: PublicLinkRefusalResponse;
} & SettingsProps) {
  const card = createMockCard({
    name: "My Cool Question",
    public_uuid: hasPublicLink && isPublicSharingEnabled ? "1337bad801" : null,
    ...questionOverrides,
  });

  const state = setupState({
    isPublicSharingEnabled,
    isEmbeddingEnabled,
    isEmailSetup,
    isSlackSetup,
    isAdmin,
    canManageSubscriptions,
    isEnterprise,
    card,
  });

  const user = checkNotNull(state.currentUser);

  setupListNotificationEndpoints({ card_id: card.id }, alerts);
  setupPublicLinkRefusalEndpoint(
    { model: "card", id: card.id },
    publicLinkRefusal,
  );
  setupUsersEndpoints([user]);
  setupUserRecipientsEndpoint({
    users: [user],
  });
  setupWebhookChannelsEndpoint();

  if (isEnterprise) {
    setupEnterpriseOnlyPlugin("audit_app");
    setupEnterpriseOnlyPlugin("application_permissions");
    setupEnterpriseOnlyPlugin("official_collections");
  }

  renderWithProviders(
    <div>
      <QuestionSharingMenu
        question={new Question(card, createMockMetadata())}
      />
      <FakeSidebar />
    </div>,
    { storeInitialState: state },
  );

  // Wait for the admin menu button to settle so async endpoint mocks resolve
  // inside act. Non-admin menus render synchronously, and model, archived and
  // instance analytics questions render nothing at all.
  const isModel = questionOverrides.type === "model";
  const isArchived = questionOverrides.archived === true;
  const isInstanceAnalytics =
    questionOverrides.collection?.type === "instance-analytics";
  if (isAdmin && !isModel && !isArchived && !isInstanceAnalytics) {
    await screen.findByTestId("sharing-menu-button");
  }
}

export const openMenu = async () => {
  await userEvent.click(screen.getByTestId("sharing-menu-button"));
};

import { t } from "ttag";

import { AdminNavItem } from "metabase/admin/components/AdminNav";
import { UpsellGem } from "metabase/common/components/upsells/components";
import { useLocation } from "metabase/router";
import { useSetting } from "metabase/settings";

import { useHasTenantSettings } from "./hooks";
import { tenantsUrl } from "./pages/TenantsPage/urls";

export function getAiControlsNavItems() {
  return <AiControlsNavItems />;
}

export function getAiControlsUpsellNavItems() {
  return <AiControlsUpsellNavItems />;
}

function AiControlsNavItems() {
  const isConfigured = useSetting("llm-metabot-configured?");
  const isMcpEnabled = useSetting("mcp-enabled?");
  const areAiFeaturesEnabled = useSetting("ai-features-enabled?");
  const hasTenantSettings = useHasTenantSettings();

  if (!areAiFeaturesEnabled) {
    return null;
  }

  return (
    <>
      <AdminNavItem
        icon="lock"
        label={t`Usage controls`}
        folderPattern="usage-controls"
        disabled={!isConfigured && !isMcpEnabled}
      >
        {isConfigured && (
          <AdminNavItem
            label={t`AI feature access`}
            path="/admin/metabot/usage-controls/ai-feature-access"
          />
        )}
        {isMcpEnabled && (
          <AdminNavItem
            label={t`MCP tools access`}
            path="/admin/metabot/usage-controls/mcp-tools-access"
          />
        )}
        {isConfigured && (
          <AdminNavItem
            label={t`Limits`}
            path="/admin/metabot/usage-controls/ai-usage-limits"
          />
        )}
      </AdminNavItem>
      <AdminNavItem
        icon="palette"
        label={t`Customization`}
        path="/admin/metabot/customization"
        disabled={!isConfigured}
      />
      <AdminNavItem
        icon="document"
        label={t`System prompts`}
        folderPattern="system-prompts"
        disabled={!isConfigured}
      >
        <AdminNavItem
          label={t`AI chat`}
          path="/admin/metabot/system-prompts/metabot-chat"
          disabled={!isConfigured}
        />
        <AdminNavItem
          label={t`Natural language queries`}
          path="/admin/metabot/system-prompts/natural-language-queries"
          disabled={!isConfigured}
        />
        <AdminNavItem
          label={t`SQL generation`}
          path="/admin/metabot/system-prompts/sql-generation"
          disabled={!isConfigured}
        />
      </AdminNavItem>
      {hasTenantSettings && <TenantsNavItem disabled={!isConfigured} />}
    </>
  );
}

type TenantsNavItemProps = { disabled: boolean };

/** Stays active on the page of a tenant, and leads from there back to the list of tenants. */
function TenantsNavItem({ disabled }: TenantsNavItemProps) {
  const { pathname, search } = useLocation();
  const isTenantPage = pathname.startsWith(`${tenantsUrl()}/`);

  return (
    <AdminNavItem
      icon="globe"
      label={t`Tenants`}
      path={tenantsUrl(isTenantPage ? search : "")}
      active={isTenantPage || pathname === tenantsUrl()}
      disabled={disabled}
    />
  );
}

function AiControlsUpsellNavItems() {
  return (
    <>
      <AdminNavItem
        icon="lock"
        label={t`Usage controls`}
        path="/admin/metabot/usage-controls/ai-feature-access"
        rightSection={<UpsellGem.New size={14} />}
      />
      <AdminNavItem
        icon="palette"
        label={t`Customization`}
        path="/admin/metabot/customization"
        rightSection={<UpsellGem.New size={14} />}
      />
      <AdminNavItem
        icon="document"
        label={t`System prompts`}
        path="/admin/metabot/system-prompts/metabot-chat"
        rightSection={<UpsellGem.New size={14} />}
      />
    </>
  );
}

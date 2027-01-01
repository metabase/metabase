import { useState } from "react";
import { t } from "ttag";

import {
  FilterPill,
  FilterSection,
  ListFilterPopover,
} from "metabase/common/components/ListFilterPopover";
import type { NotificationRunStatus } from "metabase-types/api";

import type { WebhooksFilterDraft, WebhooksUrlState } from "../types";
import { hasActiveFilters } from "../utils";

type WebhooksFiltersProps = {
  state: WebhooksUrlState;
  onChange: (patch: Partial<WebhooksUrlState>) => void;
};

const stateToDraft = (state: WebhooksUrlState): WebhooksFilterDraft => ({
  active: state.active,
  last_delivery_status: state.last_delivery_status,
});

export const WebhooksFilters = ({ state, onChange }: WebhooksFiltersProps) => {
  const [draft, setDraft] = useState(() => stateToDraft(state));

  const toggleActive = (isActive: boolean) => {
    setDraft((prev) => ({
      ...prev,
      active: prev.active === isActive ? null : isActive,
    }));
  };

  const toggleLastDeliveryStatus = (status: NotificationRunStatus) => {
    setDraft((prev) => ({
      ...prev,
      last_delivery_status:
        prev.last_delivery_status === status ? null : status,
    }));
  };

  return (
    <ListFilterPopover
      hasActiveFilters={hasActiveFilters(state)}
      onOpen={() => setDraft(stateToDraft(state))}
      onApply={() => onChange({ ...draft, page: 0 })}
      onClear={() =>
        onChange({ active: null, last_delivery_status: null, page: 0 })
      }
    >
      <FilterSection label={t`Status`}>
        <FilterPill
          icon="play"
          label={t`Active`}
          selected={draft.active === true}
          onClick={() => toggleActive(true)}
        />
        <FilterPill
          icon="pause"
          label={t`Paused`}
          selected={draft.active === false}
          onClick={() => toggleActive(false)}
        />
      </FilterSection>

      <FilterSection label={t`Last delivery`}>
        <FilterPill
          icon="verified_round"
          label={t`Successful`}
          selected={draft.last_delivery_status === "successful"}
          onClick={() => toggleLastDeliveryStatus("successful")}
        />
        <FilterPill
          icon="warning_round"
          label={t`Failed`}
          selected={draft.last_delivery_status === "failing"}
          onClick={() => toggleLastDeliveryStatus("failing")}
        />
      </FilterSection>
    </ListFilterPopover>
  );
};

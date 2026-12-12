import { useState } from "react";
import { t } from "ttag";

import { SidebarSection } from "metabase/common/components/DetailSidebar";
import { Select, Stack, Textarea } from "metabase/ui";

import type { QualityCheck, UpdateQualityCheckRequest } from "../../types";
import { getScheduleOptions } from "../../utils";

type QualityCheckSettingsProps = {
  check: QualityCheck;
  onUpdate: (request: UpdateQualityCheckRequest) => void;
};

/**
 * The fields of a check that can change after it's created. Each saves on its
 * own: the schedule when it's picked, the description when the field loses focus.
 */
export function QualityCheckSettings({
  check,
  onUpdate,
}: QualityCheckSettingsProps) {
  const [description, setDescription] = useState(check.description ?? "");

  const handleDescriptionBlur = () => {
    const newDescription = description.trim() || null;
    if (newDescription !== check.description) {
      onUpdate({ description: newDescription });
    }
  };

  return (
    <SidebarSection title={t`Settings`}>
      <Stack gap="lg">
        <Select
          label={t`Schedule`}
          data={getScheduleOptions()}
          value={check.schedule}
          onChange={(schedule) => onUpdate({ schedule })}
        />
        <Textarea
          label={t`Description`}
          value={description}
          onChange={(event) => setDescription(event.currentTarget.value)}
          onBlur={handleDescriptionBlur}
        />
      </Stack>
    </SidebarSection>
  );
}

import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Anchor, FixedSizeIcon, Group, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Card, IconName } from "metabase-types/api";

type LocationSectionProps = {
  card: Card;
};

export function LocationSection({ card }: LocationSectionProps) {
  return (
    <Stack role="region" aria-label={t`Location`} gap="sm">
      {card.collection != null && (
        <LocationLink
          label={card.collection.name}
          icon="folder"
          to={Urls.collection(card.collection)}
        />
      )}
      <LocationLink
        label={card.name}
        icon="model"
        to={Urls.card({ id: card.id, name: card.name })}
      />
    </Stack>
  );
}

type LocationLinkProps = {
  label: string;
  icon: IconName;
  to: string;
};

function LocationLink({ icon, label, to }: LocationLinkProps) {
  return (
    <Anchor component={Link} lh="1rem" to={to} target="_blank">
      <Group gap="sm" wrap="nowrap">
        <FixedSizeIcon name={icon} />
        {label}
      </Group>
    </Anchor>
  );
}

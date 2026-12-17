import { useGetCardQuery } from "metabase/api";
import { ForwardRefLink } from "metabase/common/components/Link";
import { modelIconMap } from "metabase/common/utils/icon";
import { Anchor, FixedSizeIcon, Group } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CardTest } from "metabase-types/api";

type CardLinkProps = {
  readonly test: CardTest;
};

export function CardLink({ test }: CardLinkProps) {
  const { currentData: card } = useGetCardQuery({ id: test.card_id });

  if (!card) {
    return null;
  }

  const url =
    card.type === "metric" ? Urls.dataStudioMetric(card.id) : Urls.card(card);
  return (
    <Group gap="sm" wrap="nowrap">
      <FixedSizeIcon name={modelIconMap[card.type]} c="core-brand" />
      <Anchor component={ForwardRefLink} to={url}>
        {card.name}
      </Anchor>
    </Group>
  );
}

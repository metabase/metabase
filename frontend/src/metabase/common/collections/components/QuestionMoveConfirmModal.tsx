import { useEffect, useMemo } from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";
import { jt, msgid, ngettext, t } from "ttag";
import { first } from "underscore";

import { useGetMultipleCardsDashboardsQuery } from "metabase/api";
import { canSaveToDashboard } from "metabase/common/collections/utils";
import {
  Button,
  Flex,
  List,
  Loader,
  Modal,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import type {
  CardId,
  Collection,
  CollectionItem,
  Dashboard,
  DashboardId,
} from "metabase-types/api";

export type CardDashboards = {
  cardId: CardId;
  dashboards: {
    dashboardId: DashboardId;
    name: string;
  }[];
};
export type Destination =
  | (Pick<Collection, "id"> & { model: "collection" })
  | (Pick<Dashboard, "id"> & { model: "dashboard" });

export const QuestionMoveConfirmModal = ({
  selectedItems = [],
  onConfirm,
  onClose,
  destination,
  errorMessage,
}: {
  selectedItems: Pick<CollectionItem, "id" | "model" | "name">[];
  onConfirm: () => void;
  onClose: () => void;
  destination: Destination | null;
  errorMessage?: string;
}) => {
  const onConfirmRef = useLatest(onConfirm);
  const { currentData: cardDashboards, isFetching: isLoading } =
    useGetMultipleCardsDashboardsQuery(
      {
        card_ids: selectedItems.map((s) => s.id),
      },
      {
        refetchOnMountOrArgChange: true,
      },
    );

  const cardsThatAppearInOtherDashboards = useMemo(
    () =>
      cardDashboards?.filter((cd) => {
        if (cd.dashboards.length === 0) {
          return false;
        }

        if (cd.dashboards.length > 1) {
          return true;
        }

        return first(cd.dashboards)?.id !== destination?.id;
      }),
    [destination, cardDashboards],
  );

  const hasNoCardsThatAppearInOtherDashboards =
    !isLoading &&
    Array.isArray(cardsThatAppearInOtherDashboards) &&
    cardsThatAppearInOtherDashboards.length === 0;

  // Based on the results of fetching the data, if we find that the only dashboard
  // that will be affected is the destination dashboard, there is no need to display
  // a message and we can automatically confirm. We put onConfirm in a ref so that it doesn't
  // cause the useEffect to fire
  useEffect(
    function autoConfirmIfUserConsentNotRequired() {
      if (hasNoCardsThatAppearInOtherDashboards) {
        onConfirmRef.current();
      }
    },
    [hasNoCardsThatAppearInOtherDashboards, onConfirmRef],
  );

  const hasError = cardDashboards?.some((cd) =>
    cd.dashboards.some((d) => d.error),
  );

  const heading = useMemo(() => {
    if (isLoading) {
      return null;
    } else if (hasError) {
      return getErrorHeading(selectedItems);
    } else if (cardsThatAppearInOtherDashboards) {
      return getHeading(selectedItems);
    }
  }, [isLoading, hasError, cardsThatAppearInOtherDashboards, selectedItems]);

  const content = useMemo(() => {
    // a bunch of weird checks to keep TS happy. destination should never be null if we're displaying the modal,
    // is isLoading will never be true if cardsThatAppearInOtherDashboards is defined.
    if (
      isLoading ||
      !Array.isArray(cardsThatAppearInOtherDashboards) ||
      !destination
    ) {
      return (
        <Flex
          direction="column"
          justify="center"
          align="center"
          gap="2rem"
          py="3rem"
        >
          <Loader size="lg" />
          <Title order={2}>{t`Checking on some things...`}</Title>
        </Flex>
      );
    } else {
      if (hasError) {
        return (
          <>
            <Text>{getErrorMessage(selectedItems)}</Text>
            <Modal.Footer>
              <Button onClick={onClose}>{t`Okay`}</Button>
            </Modal.Footer>
          </>
        );
      } else {
        return (
          <>
            <Stack gap="sm">
              <Text>{getMoveMessage(selectedItems)}</Text>
              <List>
                {cardsThatAppearInOtherDashboards.map((cd) => {
                  const card = selectedItems.find(
                    (item) =>
                      item.id === cd.card_id && canSaveToDashboard(item.model),
                  );

                  const dashboardNames = cd.dashboards
                    .filter((d) => d.id !== destination.id)
                    .map((d) => d.name);

                  return (
                    <List.Item key={`card-${cd.card_id}`}>
                      <Text>{jt`${(
                        <Text key="name" component="span" fw={700}>
                          {card?.name}
                        </Text>
                      )} will be removed from ${(
                        <DashboardNames key="names" names={dashboardNames} />
                      )}`}</Text>
                    </List.Item>
                  );
                })}
              </List>
            </Stack>

            <Modal.Footer>
              {errorMessage && (
                <Text c="feedback-negative" flex={1}>
                  {errorMessage}
                </Text>
              )}
              <Button variant="subtle" color="neutral" onClick={onClose}>
                {t`Cancel`}
              </Button>
              <Button variant="filled" onClick={onConfirm}>
                {ngettext(msgid`Move it`, `Move them`, selectedItems.length)}
              </Button>
            </Modal.Footer>
          </>
        );
      }
    }
  }, [
    isLoading,
    cardsThatAppearInOtherDashboards,
    onClose,
    onConfirm,
    destination,
    selectedItems,
    hasError,
    errorMessage,
  ]);

  return (
    <Modal
      opened={isLoading || !hasNoCardsThatAppearInOtherDashboards}
      title={heading}
      onClose={onClose}
      size="lg"
      withCloseButton={!isLoading}
    >
      {content}
    </Modal>
  );
};

type MovedItem = Pick<CollectionItem, "model">;

type MovedItemKind = "question" | "analysis" | "item";

function getMovedItemKind(items: MovedItem[]): MovedItemKind {
  if (items.every((item) => item.model === "card")) {
    return "question";
  }
  if (items.every((item) => item.model === "product-analysis")) {
    return "analysis";
  }
  return "item";
}

const getHeading = (items: MovedItem[]) =>
  match(getMovedItemKind(items))
    .with("question", () =>
      ngettext(
        msgid`Move this question?`,
        `Move these questions?`,
        items.length,
      ),
    )
    .with("analysis", () =>
      ngettext(
        msgid`Move this analysis?`,
        `Move these analyses?`,
        items.length,
      ),
    )
    .with("item", () =>
      ngettext(msgid`Move this item?`, `Move these items?`, items.length),
    )
    .exhaustive();

const getMoveMessage = (items: MovedItem[]) =>
  match(getMovedItemKind(items))
    .with(
      "question",
      () =>
        t`Moving a question into a dashboard removes it from all other dashboards it appears in`,
    )
    .with(
      "analysis",
      () =>
        t`Moving an analysis into a dashboard removes it from all other dashboards it appears in`,
    )
    .with(
      "item",
      () =>
        t`Moving an item into a dashboard removes it from all other dashboards it appears in`,
    )
    .exhaustive();

const getErrorHeading = (items: MovedItem[]) =>
  match(getMovedItemKind(items))
    .with("question", () =>
      ngettext(
        msgid`Can't move this question into a dashboard`,
        `Can't move these questions into a dashboard`,
        items.length,
      ),
    )
    .with("analysis", () =>
      ngettext(
        msgid`Can't move this analysis into a dashboard`,
        `Can't move these analyses into a dashboard`,
        items.length,
      ),
    )
    .with("item", () =>
      ngettext(
        msgid`Can't move this item into a dashboard`,
        `Can't move these items into a dashboard`,
        items.length,
      ),
    )
    .exhaustive();

const getErrorMessage = (items: MovedItem[]) =>
  match(getMovedItemKind(items))
    .with("question", () =>
      ngettext(
        msgid`This question currently appears in a dashboard that you don't have permission to edit.`,
        `Some of these questions currently appear in dashboards that you don't have permission to edit.`,
        items.length,
      ),
    )
    .with("analysis", () =>
      ngettext(
        msgid`This analysis currently appears in a dashboard that you don't have permission to edit.`,
        `Some of these analyses currently appear in dashboards that you don't have permission to edit.`,
        items.length,
      ),
    )
    .with("item", () =>
      ngettext(
        msgid`This item currently appears in a dashboard that you don't have permission to edit.`,
        `Some of these items currently appear in dashboards that you don't have permission to edit.`,
        items.length,
      ),
    )
    .exhaustive();

const DashboardNames = ({ names }: { names: string[] }) => {
  if (names.length === 0) {
    return null;
  } else if (names.length === 1) {
    return (
      <Text component="span" fw={700}>
        {names[0]}
      </Text>
    );
  } else {
    const lastName = names.slice(-1);
    const restOfNames = names.slice(0, -1);

    return [
      ...restOfNames.map((name, i, arr) => (
        <Text component="span" key={`dashboard-${name}`}>
          <Text component="span" fw={700}>
            {name}
          </Text>
          {i < arr.length - 1 ? ", " : ""}
        </Text>
      )),
      <Text component="span" key={`dashboard-${lastName}`}>
        {t` and `}
        <Text component="span" fw={700}>
          {lastName}
        </Text>
      </Text>,
    ];
  }
};

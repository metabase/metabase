import { t } from "ttag";

import { useGetCardQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Sidesheet } from "metabase/common/components/Sidesheet";
import {
  NOT_FOUND_ITEM,
  parseItem,
} from "metabase/embedding/permission-preview/item";
import { ActionIcon, Box, Flex, Icon, Stack, Title } from "metabase/ui";
import { useGetPermissionDebugQuery } from "metabase-enterprise/api";
import type { CardId, UserId } from "metabase-types/api";

import { ExplainAccessBody } from "./ExplainAccessBody";
import { BodyText, ItemLine } from "./ExplainAccessParts";

interface ExplainAccessProps {
  userId: UserId;
  userName: string;
  /** The item the frame shows, as `type/id` */
  item: string;
  /** Over the frame, for a window too narrow to show it beside the frame */
  isSheet: boolean;
  onClose: () => void;
}

/** Says why the person can or can't open the question the frame shows */
export function ExplainAccess({
  userId,
  userName,
  item,
  isSheet,
  onClose,
}: ExplainAccessProps) {
  const content = (
    <ExplainAccessContent
      key={item}
      userId={userId}
      userName={userName}
      item={item}
    />
  );

  if (isSheet) {
    return (
      <Sidesheet
        isOpen
        size="sm"
        withOverlay={false}
        title={t`Explain access`}
        onClose={onClose}
      >
        {content}
      </Sidesheet>
    );
  }
  return (
    <Box
      component="aside"
      aria-label={t`Explain access`}
      w="30rem"
      flex="none"
      h="100%"
      style={{
        overflowY: "auto",
        borderLeft: "1px solid var(--mb-color-border-neutral)",
      }}
    >
      <Flex px="xl" pt="xl" pb="lg" align="center" justify="space-between">
        <Title order={4} lh="1.25rem">{t`Explain access`}</Title>
        <ActionIcon aria-label={t`Close`} size="lg" onClick={onClose}>
          <Icon name="close" />
        </ActionIcon>
      </Flex>
      <Box px="xl" pb="xl">
        {content}
      </Box>
    </Box>
  );
}

type ExplainAccessContentProps = Pick<
  ExplainAccessProps,
  "userId" | "userName" | "item"
>;

function ExplainAccessContent({
  userId,
  userName,
  item,
}: ExplainAccessContentProps) {
  const parsed = parseItem(item);

  if (parsed?.type === "question") {
    return (
      <ExplainedQuestion userId={userId} userName={userName} id={parsed.id} />
    );
  }
  return (
    <BodyText c="text-secondary">
      {item === NOT_FOUND_ITEM
        ? t`Couldn't explain this access.`
        : t`Open a question to see why they can or can't open it.`}
    </BodyText>
  );
}

interface ExplainedQuestionProps {
  userId: UserId;
  userName: string;
  id: CardId;
}

function ExplainedQuestion({ userId, userName, id }: ExplainedQuestionProps) {
  const card = useGetCardQuery({ id });
  const request = { user_id: userId, model_id: id };
  const read = useGetPermissionDebugQuery({
    ...request,
    action_type: "card/read",
  });
  const query = useGetPermissionDebugQuery({
    ...request,
    action_type: "card/query",
  });
  const download = useGetPermissionDebugQuery({
    ...request,
    action_type: "card/download-data",
  });

  const error = read.error ?? query.error ?? download.error;
  const answers = read.currentData &&
    query.currentData && {
      read: read.currentData,
      query: query.currentData,
    };

  return (
    <Stack gap="xl">
      <ItemLine name={card.currentData?.name ?? ""} userName={userName} />
      <LoadingAndErrorWrapper
        loading={!error && !(answers && download.currentData)}
        error={error ? t`Couldn't explain this access.` : null}
      >
        {answers && download.currentData && (
          <ExplainAccessBody
            userName={userName}
            answers={answers}
            download={download.currentData}
          />
        )}
      </LoadingAndErrorWrapper>
    </Stack>
  );
}

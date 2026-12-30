import { type JSX, useMemo } from "react";
import { useAsyncFn } from "react-use";
import { t } from "ttag";

import {
  useUndoUnsubscribeFromNotificationByEmailMutation,
  useUndoUnsubscribeFromPulseMutation,
  useUnsubscribeFromNotificationByEmailMutation,
  useUnsubscribeFromPulseMutation,
} from "metabase/api";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LighthouseIllustration } from "metabase/common/components/LighthouseIllustration";
import { LogoIcon } from "metabase/common/components/LogoIcon";
import { MetabotLogo } from "metabase/common/components/MetabotLogo";
import { LoadingSkeleton } from "metabase/common/components/Skeletons";
import { useSelector } from "metabase/redux";
import { useSearchParams } from "metabase/router";
import { getLoginPageIllustration } from "metabase/selectors/whitelabel";
import {
  Box,
  Button,
  Center,
  Flex,
  Icon,
  Skeleton,
  Stack,
  Text,
} from "metabase/ui";

import S from "./Unsubscribe.module.css";

type UnsubscribeAction =
  | { type: "unsubscribe" }
  | { type: "undo"; undoToken: string };

export const UnsubscribePage = (): JSX.Element => {
  const [searchParams] = useSearchParams();

  const hash = searchParams.get("hash") ?? undefined;
  const email = searchParams.get("email") ?? undefined;
  const pulseId = searchParams.get("pulse-id") ?? undefined;
  const notificationHandlerId =
    searchParams.get("notification-handler-id") ?? undefined;

  const { data, isLoading, error, hasValidParams, changeSubscription } =
    useUnsubscribeRequest({ hash, email, pulseId, notificationHandlerId });

  if (!hasValidParams) {
    return <NotFound />;
  }

  if (error) {
    return (
      <UnsubscribeRoot>
        <ErrorDisplay />
      </UnsubscribeRoot>
    );
  }

  if (isLoading) {
    return (
      <UnsubscribeRoot>
        <SubscriptionChangeSkeleton />
      </UnsubscribeRoot>
    );
  }

  if (!data) {
    return (
      <UnsubscribeRoot>
        <Stack align="center">
          <Text fw={700} c="text-secondary" ta="center">
            {t`Unsubscribe from these emails?`}
          </Text>
          <Text c="text-secondary" ta="center">
            {email}
          </Text>
          <Button
            variant="filled"
            onClick={() => changeSubscription({ type: "unsubscribe" })}
          >
            {t`Confirm unsubscribe`}
          </Button>
        </Stack>
      </UnsubscribeRoot>
    );
  }

  return (
    <UnsubscribeRoot>
      {data.type === "unsubscribe" ? (
        <SuccessfulUnsubscribe
          title={data.title}
          action={() =>
            changeSubscription({ type: "undo", undoToken: data.undo_token })
          }
        />
      ) : (
        <SuccessfulResubscribe
          title={data.title}
          action={() => changeSubscription({ type: "unsubscribe" })}
        />
      )}
    </UnsubscribeRoot>
  );
};

function SuccessfulUnsubscribe({ title, action }: SubscriptionDetailProps) {
  return (
    <SuccessfulRequestWrapper
      text={
        title
          ? t`You've unsubscribed from "${title}".`
          : t`You've unsubscribed.`
      }
      buttonText={t`Undo`}
      action={action}
    />
  );
}

function SuccessfulResubscribe({ title, action }: SubscriptionDetailProps) {
  return (
    <SuccessfulRequestWrapper
      text={
        title
          ? t`You're subscribed to "${title}" again.`
          : t`You're subscribed again.`
      }
      buttonText={t`Unsubscribe`}
      action={action}
    />
  );
}

function SuccessfulRequestWrapper({
  text,
  buttonText,
  action,
}: SubscriptionWrapperProps) {
  return (
    <Stack align="center">
      <Center bg="background_surface-brand-subtle" p="lg" bdrs="100%">
        <Icon name="check" size={30} c="core-brand" />
      </Center>
      <Text fw={700} c="text-secondary" mb="0.75rem" ta="center">
        {text}
      </Text>
      <Button variant="filled" onClick={action}>
        {buttonText}
      </Button>
    </Stack>
  );
}

function SubscriptionChangeSkeleton() {
  return (
    <LoadingSkeleton align="center">
      <Skeleton h={62} w={62} circle />
      <Stack gap="sm" align="center" w="100%" mb="0.75rem">
        <Skeleton h={14} w="90%" radius="xs" />
        <Skeleton h={14} w="60%" radius="xs" />
      </Stack>
      <Skeleton h={40} w={96} radius="sm" />
    </LoadingSkeleton>
  );
}

function useUnsubscribeRequest({
  hash,
  email,
  pulseId,
  notificationHandlerId,
}: UseUnsubscribeProps) {
  const params = useMemo(() => {
    if (!hash || !email) {
      return undefined;
    }

    if (notificationHandlerId) {
      return {
        hash,
        email,
        "notification-handler-id": notificationHandlerId,
      };
    }

    if (pulseId) {
      return {
        hash,
        email,
        "pulse-id": pulseId,
      };
    }

    return undefined;
  }, [hash, email, pulseId, notificationHandlerId]);

  const [unsubscribeFromPulse] = useUnsubscribeFromPulseMutation();
  const [undoUnsubscribeFromPulse] = useUndoUnsubscribeFromPulseMutation();
  const [unsubscribeFromNotification] =
    useUnsubscribeFromNotificationByEmailMutation();
  const [undoUnsubscribeFromNotification] =
    useUndoUnsubscribeFromNotificationByEmailMutation();

  const [{ value: data, loading: isLoading, error }, changeSubscription] =
    useAsyncFn(
      async (action: UnsubscribeAction) => {
        if (!params) {
          throw new Error("missing required parameters");
        }

        if (action.type === "unsubscribe") {
          const unsubscribe = notificationHandlerId
            ? unsubscribeFromNotification
            : unsubscribeFromPulse;
          return { ...(await unsubscribe(params).unwrap()), type: action.type };
        }

        const undo = notificationHandlerId
          ? undoUnsubscribeFromNotification
          : undoUnsubscribeFromPulse;
        return {
          ...(await undo({ undo_token: action.undoToken }).unwrap()),
          type: action.type,
        };
      },
      [
        params,
        notificationHandlerId,
        unsubscribeFromPulse,
        undoUnsubscribeFromPulse,
        unsubscribeFromNotification,
        undoUnsubscribeFromNotification,
      ],
    );

  return {
    data,
    isLoading,
    error,
    hasValidParams: Boolean(params),
    changeSubscription,
  };
}

function UnsubscribeRoot({ children }: { children: JSX.Element }) {
  const loginPageIllustration = useSelector(getLoginPageIllustration);
  return (
    <Flex pos="relative" mih="100%" bg="background_page-secondary">
      {loginPageIllustration &&
        (loginPageIllustration.isDefault ? (
          <LighthouseIllustration />
        ) : (
          <Box
            data-testid="unsubscribe-page-illustration"
            pos="absolute"
            inset={0}
            bgsz="100% auto"
            bgr="no-repeat"
            bgp="right bottom"
            style={{ backgroundImage: `url("${loginPageIllustration.src}")` }}
          />
        ))}
      <Box pos="relative" flex={1}>
        <Center mih={"100%"} miw={"100%"}>
          <Stack>
            <LogoIcon height={65}></LogoIcon>
            <Flex
              className={S.shadow}
              direction="column"
              align="center"
              justify="center"
              w={{ base: "100%", sm: "30.875rem" }}
              miw="35rem"
              mih="20rem"
              mt="xl"
              py="xxxl"
              px={{ base: "xl", sm: "3.5rem" }}
              bg="background_page-primary"
              bdrs="xs"
            >
              {children}
            </Flex>
          </Stack>
        </Center>
      </Box>
    </Flex>
  );
}

function ErrorDisplay() {
  return (
    <Stack align="center" gap="xxs" aria-label="error message">
      <MetabotLogo className={S.logo} variant="sad" />
      <Text
        fw={700}
        fz="md"
        mt={"1.5rem"}
      >{t`Whoops, something went wrong.`}</Text>
      <Text fz="md">{t`Please give it a minute and try again`}</Text>
    </Stack>
  );
}

interface SubscriptionDetailProps {
  title: string | undefined;
  action: () => void;
}

interface SubscriptionWrapperProps {
  text: string | string[];
  buttonText: string;
  action: () => void;
}

interface UseUnsubscribeProps {
  hash: string | undefined;
  email: string | undefined;
  pulseId: string | undefined;
  notificationHandlerId: string | undefined;
}

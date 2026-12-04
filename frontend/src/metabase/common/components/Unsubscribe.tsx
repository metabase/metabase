import type { Location } from "history";
import { useMemo } from "react";
import { useAsyncFn } from "react-use";
import { t } from "ttag";

import Button from "metabase/common/components/Button";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LighthouseIllustration } from "metabase/common/components/LighthouseIllustration";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import LogoIcon from "metabase/common/components/LogoIcon";
import { useSelector } from "metabase/lib/redux";
import { getLoginPageIllustration } from "metabase/selectors/whitelabel";
import {
  NotificationUnsubscribeApi,
  PulseUnsubscribeApi,
} from "metabase/services";
import { Center, Stack, Text } from "metabase/ui";
import type {
  UnsubscribeRequest,
  UnsubscribeResponse,
} from "metabase-types/api";

import {
  CheckmarkIcon,
  LayoutBody,
  LayoutCard,
  LayoutIllustration,
  LayoutRoot,
  StyledMetabotLogo,
} from "./Unsubscribe.styled";

type UnsubscribeAction =
  | { type: "unsubscribe" }
  | { type: "undo"; undoToken: string };

type UnsubscribeResult = { title?: UnsubscribeResponse["title"] } & (
  | { type: "unsubscribe"; undo_token: UnsubscribeResponse["undo_token"] }
  | { type: "undo" }
);

export const UnsubscribePage = ({
  location,
}: UnsubscribeProps): JSX.Element => {
  const hash = location?.query?.hash;
  const email = location?.query?.email;
  const pulseId = location?.query?.["pulse-id"];
  const notificationHandlerId = location?.query?.["notification-handler-id"];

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
        <LoadingAndErrorWrapper loading={isLoading} />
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
            primary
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
          title={data?.title}
          action={() =>
            changeSubscription({ type: "undo", undoToken: data.undo_token })
          }
        />
      ) : (
        <SuccessfulResubscribe
          title={data?.title}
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
      <CheckmarkIcon name="check" size={30} />
      <Text fw={700} c="text-secondary" mb="0.75rem" ta="center">
        {text}
      </Text>
      <Button primary onClick={action}>
        {buttonText}
      </Button>
    </Stack>
  );
}

function useUnsubscribeRequest({
  hash,
  email,
  pulseId,
  notificationHandlerId,
}: UseUnsubscribeProps) {
  const params = useMemo<UnsubscribeRequest | undefined>(() => {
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

  const [{ value: data, loading: isLoading, error }, changeSubscription] =
    useAsyncFn(
      async (action: UnsubscribeAction): Promise<UnsubscribeResult> => {
        if (!params) {
          throw new Error("missing required parameters");
        }

        const api = notificationHandlerId
          ? NotificationUnsubscribeApi
          : PulseUnsubscribeApi;
        const response: unknown =
          action.type === "unsubscribe"
            ? await api.unsubscribe(params)
            : await api.undo_unsubscribe({ undo_token: action.undoToken });
        const title =
          response !== null &&
          typeof response === "object" &&
          "title" in response &&
          typeof response.title === "string"
            ? response.title
            : undefined;

        if (action.type === "undo") {
          return { type: action.type, title };
        }

        if (
          response === null ||
          typeof response !== "object" ||
          !("undo_token" in response) ||
          typeof response.undo_token !== "string"
        ) {
          throw new Error("missing undo token");
        }

        return {
          type: action.type,
          title,
          undo_token: response.undo_token,
        };
      },
      [params, notificationHandlerId],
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
    <LayoutRoot>
      {loginPageIllustration &&
        (loginPageIllustration.isDefault ? (
          <LighthouseIllustration />
        ) : (
          <LayoutIllustration
            data-testid="unsubscribe-page-illustration"
            backgroundImageSrc={loginPageIllustration.src}
          />
        ))}
      <LayoutBody>
        <Center mih={"100%"} miw={"100%"}>
          <Stack>
            <LogoIcon height={65}></LogoIcon>
            <LayoutCard>{children}</LayoutCard>
          </Stack>
        </Center>
      </LayoutBody>
    </LayoutRoot>
  );
}

function ErrorDisplay() {
  return (
    <Stack align="center" gap="xs" aria-label="error message">
      <StyledMetabotLogo variant="sad" />
      <Text
        fw={700}
        fz="md"
        mt={"1.5rem"}
      >{t`Whoops, something went wrong.`}</Text>
      <Text fz="md">{t`Please give it a minute and try again`}</Text>
    </Stack>
  );
}

type UnsubscribeQueryString = Partial<{
  hash: string;
  email: string;
  "pulse-id": string;
  "notification-handler-id": string;
}>;

interface UnsubscribeProps {
  location: Location<UnsubscribeQueryString>;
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

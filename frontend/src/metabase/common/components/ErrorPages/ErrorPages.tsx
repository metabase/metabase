/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import { forwardRef } from "react";
import { t } from "ttag";

import NoResults from "assets/img/no_results.svg";
import { EmptyState } from "metabase/common/components/EmptyState";
import { ErrorDetails } from "metabase/common/components/ErrorDetails/ErrorDetails";
import type { ErrorDetailsProps } from "metabase/common/components/ErrorDetails/types";
import { useToggle } from "metabase/common/hooks/use-toggle";
import CS from "metabase/css/core/index.css";
import QueryBuilderS from "metabase/css/query_builder.module.css";
import { useSelector } from "metabase/redux";
import { getCanGoBack, useNavigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Button, Flex, Icon, Modal, Text, Tooltip } from "metabase/ui";
import { reload } from "metabase/utils/dom";
import { isWithinIframe } from "metabase/utils/iframe";

import {
  ErrorDiagnosticModalTrigger,
  ErrorExplanationModal,
} from "./ErrorDiagnosticModal";
import S from "./ErrorPages.module.css";

interface GenericErrorProps {
  title?: string;
  message?: string;
  details: ErrorDetailsProps["details"];
}
export const GenericError = forwardRef<HTMLDivElement, GenericErrorProps>(
  function _GenericError(
    {
      title = t`Something’s gone wrong`,
      message = t`We’ve run into an error. You can try refreshing the page, or just go back.`,
      details,
    },
    ref,
  ) {
    return (
      <Flex
        ref={ref}
        className={S.root}
        direction="column"
        w="100%"
        h="100%"
        justify="center"
        align="center"
      >
        <EmptyState
          title={title}
          message={message}
          illustrationElement={
            <div
              className={cx(
                QueryBuilderS.QueryErrorImage,
                QueryBuilderS.QueryErrorImageServerError,
              )}
            />
          }
        />
        <ErrorDetails className={CS.pt2} details={details} centered />
        <ErrorDiagnosticModalTrigger />
      </Flex>
    );
  },
);

export const NotFound = ({
  title = t`We're a little lost...`,
  message = t`The page you asked for couldn't be found.`,
}: {
  title?: string;
  message?: string;
}) => (
  <Flex
    aria-label="error page"
    className={S.root}
    direction="column"
    w="100%"
    h="100%"
    justify="center"
    align="center"
  >
    <EmptyState
      illustrationElement={<img src={NoResults} />}
      title={title}
      message={message}
    />
  </Flex>
);

/**
 * Shown when a page could not be downloaded.
 *
 * Metabase serves its frontend in files named after their contents, so the files
 * a page asks for are gone once a newer version is deployed. A tab opened before
 * that deploy asks for files nobody serves any more.
 *
 * A modal, because this only renders where the app decided to keep the current
 * page. The page behind it is intact, and its unsaved work with it, so closing
 * this returns the user to it. A full page of its own would cover a page that is
 * still usable, and give no way back to it.
 */
export const ChunkLoadFailed = ({
  hasUnsavedChanges = false,
}: {
  hasUnsavedChanges?: boolean;
}) => {
  const applicationName = useSelector(getApplicationName);
  const navigate = useNavigate();
  // Going back from the first page a tab ever saw leaves Metabase, and this
  // modal is a route of its own: dismissing it has to land somewhere.
  const goBack = () => (getCanGoBack() ? navigate(-1) : navigate("/"));

  return (
    <Modal title={t`${applicationName} was updated`} opened onClose={goBack}>
      <Text my="lg">
        {hasUnsavedChanges
          ? t`This page could not be opened. Your unsaved changes are still here. Save them, then reload to get the latest version.`
          : t`This page could not be opened. Reload to get the latest version.`}
      </Text>
      <Flex justify="flex-end" gap="md">
        {/* Reloading discards unsaved work, so it leads only where there is none. */}
        <Button
          variant={hasUnsavedChanges ? "subtle" : "filled"}
          onClick={reload}
        >{t`Reload`}</Button>
        <Button
          variant={hasUnsavedChanges ? "filled" : "subtle"}
          onClick={goBack}
        >{t`Go back`}</Button>
      </Flex>
    </Modal>
  );
};

export const Unauthorized = () => (
  <Flex
    className={S.root}
    direction="column"
    w="100%"
    h="100%"
    justify="center"
    align="center"
  >
    <EmptyState
      title={t`Sorry, you don’t have permission to see that.`}
      illustrationElement={<Icon name="key" size={100} />}
    />
  </Flex>
);

export const UnavailableInWorktree = () => (
  <Flex
    className={S.root}
    direction="column"
    w="100%"
    h="100%"
    justify="center"
    align="center"
  >
    <EmptyState
      title={t`This page isn’t available in a worktree.`}
      illustrationElement={<Icon name="git_branch" size={100} />}
    />
  </Flex>
);

export const Archived = ({
  entityName,
  linkTo,
}: {
  entityName: string;
  linkTo: string;
}) => (
  <Flex
    className={S.root}
    direction="column"
    w="100%"
    h="100%"
    justify="center"
    align="center"
  >
    <EmptyState
      title={t`This ${entityName} has been archived`}
      illustrationElement={<Icon name="view_archive" size={100} />}
      link={linkTo}
    />
  </Flex>
);

export const SmallGenericError = forwardRef<
  HTMLDivElement,
  {
    message?: string;
    bordered?: boolean;
  }
>(function SmallGenericErrorInner(
  { message = t`Something’s gone wrong.`, bordered = true, ...props },
  ref,
) {
  const [isModalOpen, { turnOn: openModal, turnOff: closeModal }] =
    useToggle(false);

  const isEmbeddingIframe = isWithinIframe();

  const tooltipMessage = isEmbeddingIframe
    ? message
    : message + t` Click for more information`;

  return (
    <Flex
      ref={ref}
      className={cx(S.root, { [S.bordered]: bordered })}
      direction="column"
      w="100%"
      h="100%"
      justify="center"
      align="center"
      {...props}
    >
      <Tooltip label={tooltipMessage}>
        {isEmbeddingIframe ? (
          <Icon name="warning" c="text-secondary" />
        ) : (
          <Button
            variant="transparent"
            size="compact-md"
            color="neutral"
            leftSection={<Icon name="warning" c="text-secondary" />}
            onClick={openModal}
          />
        )}
      </Tooltip>
      <ErrorExplanationModal isModalOpen={isModalOpen} onClose={closeModal} />
    </Flex>
  );
});

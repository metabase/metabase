import cx from "classnames";
import { t } from "ttag";

import notebookModeIllustration from "assets/img/notebook_mode_illustration.png";
import notebookModeIllustration2x from "assets/img/notebook_mode_illustration@2x.png";
import sqlIllustration from "assets/img/sql_illustration.png";
import sqlIllustration2x from "assets/img/sql_illustration@2x.png";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { NoDatabasesEmptyState } from "metabase/common/components/NoDatabasesEmptyState";
import CS from "metabase/css/core/index.css";
import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { NewModelOption } from "metabase/models/components/NewModelOption";
import { useSelector } from "metabase/redux";
import { useLocation } from "metabase/router";
import { getLearnUrl } from "metabase/selectors/settings";
import { getShowMetabaseLinks } from "metabase/selectors/whitelabel";
import { getSetting } from "metabase/settings";
import { Flex, Group } from "metabase/ui";
import * as Urls from "metabase/urls";

import S from "./NewModelOptions.module.css";

const EDUCATIONAL_LINK = getLearnUrl({
  page: "metabase-basics/querying-and-dashboards/models",
  utm: { utm_campaign: "models", utm_content: "new_model_options" },
});

const NewModelOptions = () => {
  const location = useLocation();
  const buildQuestion = useQuestionFromOptsBuilder();
  const hasDataAccess = useSelector(canUserCreateQueries);
  const hasNativeWrite = useSelector(canUserCreateNativeQueries);

  const lastUsedDatabaseId = useSelector((state) =>
    getSetting(state, "last-used-native-database-id"),
  );

  const collectionId = Urls.extractEntityId(
    new URLSearchParams(location.search).get("collectionId") ?? undefined,
  );

  const showMetabaseLinks = useSelector(getShowMetabaseLinks);

  if (!hasDataAccess && !hasNativeWrite) {
    return (
      <div
        className={cx(CS.fullHeight, CS.flex, CS.alignCenter, CS.justifyCenter)}
      >
        <NoDatabasesEmptyState />
      </div>
    );
  }

  return (
    <Flex
      direction="column"
      justify="center"
      align="center"
      h="100%"
      my="auto"
      className={S.optionsRoot}
      data-testid="new-model-options"
    >
      <Group justify="center">
        {hasDataAccess && (
          <div>
            <NewModelOption
              image={{
                src: notebookModeIllustration,
                srcSet: `${notebookModeIllustration2x} 2x`,
              }}
              title={t`Use the notebook editor`}
              description={t`This automatically inherits metadata from your source tables, and gives your models drill-through.`}
              width={180}
              to={Urls.newQuestion(
                buildQuestion({ cardType: "model", collectionId }),
                { mode: "query", creationType: "custom_question" },
              )}
            />
          </div>
        )}
        {hasNativeWrite && (
          <div>
            <NewModelOption
              image={{
                src: sqlIllustration,
                srcSet: `${sqlIllustration2x} 2x`,
              }}
              title={t`Use a native query`}
              description={t`You can always fall back to a SQL or native query, which is a bit more manual.`}
              to={Urls.newQuestion(
                buildQuestion({
                  DEPRECATED_RAW_MBQL_type: "native",
                  cardType: "model",
                  collectionId,
                  DEPRECATED_RAW_MBQL_databaseId:
                    lastUsedDatabaseId || undefined,
                }),
                { mode: "query", creationType: "native_question" },
              )}
              width={180}
            />
          </div>
        )}
      </Group>

      {showMetabaseLinks && (
        <ExternalLink
          target="_blank"
          href={EDUCATIONAL_LINK}
          className={cx(CS.mt4, S.educationalButton)}
        >
          {t`What's a model?`}
        </ExternalLink>
      )}
    </Flex>
  );
};
// eslint-disable-next-line import/no-default-export -- deprecated usage
export default NewModelOptions;

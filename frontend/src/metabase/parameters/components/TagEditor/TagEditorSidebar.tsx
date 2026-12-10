import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { EmptyState } from "metabase/common/components/EmptyState";
import { SidebarContent } from "metabase/common/components/SidebarContent";
import { getVariableTemplateTags } from "metabase/querying/native";
import { Box, Tabs } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  DatabaseId,
  EmbeddingParameterVisibility,
  Parameter,
  ParameterId,
  ParameterValueOrArray,
  ParameterValuesConfig,
  TemplateTag,
  TemplateTagId,
} from "metabase-types/api";

import { TagEditorHelp } from "./TagEditorHelp";
import { TagEditorParam } from "./TagEditorParam";

type TabId = "settings" | "help";

type GetEmbeddedParamVisibility = (
  slug: string,
) => EmbeddingParameterVisibility;

interface TagEditorSidebarProps {
  question: Question;
  originalQuestion?: Question;
  sampleDatabaseId?: DatabaseId;
  setQuery: (query: Lib.Query) => void;
  setTemplateTag: (tag: TemplateTag) => void;
  setTemplateTagConfig: (
    tag: TemplateTag,
    config: ParameterValuesConfig,
  ) => void;
  setParameterValue: (
    tagId: TemplateTagId,
    value: ParameterValueOrArray | null,
  ) => void;
  onClose: () => void;
  getEmbeddedParameterVisibility: GetEmbeddedParamVisibility;
  parametersAreUserVisible?: boolean;
  parametersCanBeRequired?: boolean;
}

export function TagEditorSidebar({
  question,
  originalQuestion,
  sampleDatabaseId,
  setQuery,
  setTemplateTag,
  setTemplateTagConfig,
  setParameterValue,
  onClose,
  getEmbeddedParameterVisibility,
  parametersAreUserVisible = true,
  parametersCanBeRequired = true,
}: TagEditorSidebarProps) {
  const [section, setSection] = useState<TabId>("settings");

  const tags = getVariableTemplateTags(question.query());
  const query = question.query();
  const databaseId = Lib.databaseID(query);
  const databaseInfo = Lib.databaseDisplayInfo(query);
  const parameters = question.parameters();
  const parametersById = _.indexBy(parameters, "id");

  const handleTabChange = (tab: TabId | null) => {
    if (tab) {
      setSection(tab);
    }
  };

  return (
    <SidebarContent title={t`Variables and parameters`} onClose={onClose}>
      <div data-testid="tag-editor-sidebar">
        <Tabs value={section} onChange={handleTabChange}>
          <Tabs.List grow>
            <Tabs.Tab value="settings">{t`Settings`}</Tabs.Tab>
            <Tabs.Tab value="help">{t`Help`}</Tabs.Tab>
          </Tabs.List>
        </Tabs>

        {section === "settings" ? (
          <SettingsPane
            tags={tags}
            parametersById={parametersById}
            databaseId={databaseId}
            originalQuestion={originalQuestion}
            setTemplateTag={setTemplateTag}
            setTemplateTagConfig={setTemplateTagConfig}
            setParameterValue={setParameterValue}
            getEmbeddedParameterVisibility={getEmbeddedParameterVisibility}
            parametersAreUserVisible={parametersAreUserVisible}
            parametersCanBeRequired={parametersCanBeRequired}
          />
        ) : (
          <Box p="xl">
            <TagEditorHelp
              databaseId={databaseId}
              databaseEngine={databaseInfo?.engine}
              sampleDatabaseId={sampleDatabaseId}
              setQuery={setQuery}
              switchToSettings={() => setSection("settings")}
            />
          </Box>
        )}
      </div>
    </SidebarContent>
  );
}

interface SettingsPaneProps {
  tags: TemplateTag[];
  databaseId: DatabaseId | null;
  parametersById: Record<ParameterId, Parameter>;
  originalQuestion?: Question;
  setTemplateTag: (tag: TemplateTag) => void;
  setTemplateTagConfig: (
    tag: TemplateTag,
    config: ParameterValuesConfig,
  ) => void;
  setParameterValue: (
    tagId: TemplateTagId,
    value: ParameterValueOrArray | null,
  ) => void;
  getEmbeddedParameterVisibility: GetEmbeddedParamVisibility;
  parametersAreUserVisible?: boolean;
  parametersCanBeRequired?: boolean;
}

const SettingsPane = ({
  tags,
  parametersById,
  databaseId,
  originalQuestion,
  setTemplateTag,
  setTemplateTagConfig,
  setParameterValue,
  getEmbeddedParameterVisibility,
  parametersAreUserVisible = true,
  parametersCanBeRequired = true,
}: SettingsPaneProps) => {
  if (tags.length === 0) {
    return (
      <Box p="xl">
        <EmptyState
          message={t`Add a variable to your query, like {{variable_name}}, to configure it here.`}
        />
      </Box>
    );
  }

  return tags.map((tag) => (
    <div key={tag.id}>
      <TagEditorParam
        tag={tag}
        key={tag.name}
        parameter={parametersById[tag.id]}
        embeddedParameterVisibility={
          parametersById[tag.id]
            ? getEmbeddedParameterVisibility(parametersById[tag.id].slug)
            : null
        }
        databaseId={databaseId}
        originalQuestion={originalQuestion}
        setTemplateTag={setTemplateTag}
        setTemplateTagConfig={setTemplateTagConfig}
        setParameterValue={setParameterValue}
        parametersAreUserVisible={parametersAreUserVisible}
        parametersCanBeRequired={parametersCanBeRequired}
      />
    </div>
  ));
};

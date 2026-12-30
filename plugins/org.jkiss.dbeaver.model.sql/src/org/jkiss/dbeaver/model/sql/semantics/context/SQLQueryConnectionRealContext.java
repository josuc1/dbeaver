/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.dbeaver.model.sql.semantics.context;

import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.impl.DBObjectNameCaseTransformer;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.sql.SQLDialect;
import org.jkiss.dbeaver.model.sql.SQLSearchUtils;
import org.jkiss.dbeaver.model.sql.parser.SQLIdentifierDetector;
import org.jkiss.dbeaver.model.sql.semantics.SQLQueryVariablesSubset;
import org.jkiss.dbeaver.model.sql.semantics.model.select.SQLQueryRowsSourceModel;
import org.jkiss.dbeaver.model.struct.DBSAlias;
import org.jkiss.dbeaver.model.struct.DBSDataType;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.model.struct.DBSObjectContainer;
import org.jkiss.dbeaver.model.struct.DBSVisibilityScopeProvider;
import org.jkiss.dbeaver.model.struct.rdb.DBSSchema;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public class SQLQueryConnectionRealContext extends SQLQueryConnectionContext {
    private static final Log log = Log.getLog(SQLQueryConnectionRealContext.class);

    private final boolean validateFunctions;

    @NotNull
    private final SQLIdentifierDetector identifierDetector;
    @NotNull
    private final DBCExecutionContext executionContext;
    @NotNull
    private final Map<String, SQLQueryResultPseudoColumn> globalPseudoColumnsByCanonicalName;
    @NotNull
    private final Function<SQLQueryRowsSourceModel, List<SQLQueryResultPseudoColumn>> rowsetPseudoColumnsProvider;

    public SQLQueryConnectionRealContext(
        @NotNull SQLDialect dialect,
        @NotNull SQLQueryVariablesSubset variablesSubset,
        @NotNull SQLIdentifierDetector identifierDetector,
        @NotNull DBCExecutionContext executionContext,
        boolean validateFunctions,
        @NotNull Map<String, SQLQueryResultPseudoColumn> globalPseudoColumns,
        @NotNull Function<SQLQueryRowsSourceModel, List<SQLQueryResultPseudoColumn>> rowsetPseudoColumnsProvider
    ) {
        super(dialect, variablesSubset);
        this.validateFunctions = validateFunctions;
        this.identifierDetector = identifierDetector;
        this.executionContext = executionContext;
        this.globalPseudoColumnsByCanonicalName = globalPseudoColumns;
        this.rowsetPseudoColumnsProvider = rowsetPseudoColumnsProvider;
    }

    @NotNull
    public List<SQLQueryResultPseudoColumn> obtainRowsetPseudoColumns(@Nullable SQLQueryRowsSourceModel rowsSource) {
        return this.rowsetPseudoColumnsProvider.apply(rowsSource);
    }

    @NotNull
    @Override
    public Collection<SQLQueryResultPseudoColumn> getGlobalPseudoColumns() {
        return this.globalPseudoColumnsByCanonicalName.values();
    }

    @Override
    public boolean isDummy() {
        return false;
    }

    @Nullable
    @Override
    public DBSDataType resolveDataType(@NotNull DBRProgressMonitor monitor, @NotNull String fullTypeName) throws DBException {
        return DBUtils.resolveDataType(monitor, this.executionContext.getDataSource(), fullTypeName);
    }

    @NotNull
    @Override
    protected List<? extends DBSObject> findRealObjectsImpl(@NotNull DBRProgressMonitor monitor, @NotNull List<String> objectName) {
        if (this.executionContext.getDataSource() instanceof DBSObjectContainer container) {
            List<? extends DBSObject> objs = Collections.emptyList();
            DBSObject selectedObject = DBUtils.getSelectedObject(this.executionContext);
            if (selectedObject == null) {
                selectedObject = DBUtils.getActiveInstanceObject(this.executionContext);
            }
            DBSVisibilityScopeProvider scopeProvider =
                selectedObject instanceof DBSVisibilityScopeProvider currentScope
                    ? currentScope
                    : (this.executionContext.getDataSource() instanceof DBSVisibilityScopeProvider contextScope
                        ? contextScope : null);

            if (objectName.size() == 1) {
                try {
                    String rawName = DBUtils.getUnQuotedIdentifier(this.executionContext.getDataSource(), objectName.get(0));
                    String transformedName = DBObjectNameCaseTransformer.transformName(this.executionContext.getDataSource(), rawName);
                    if (transformedName != null) {
                        // 1. Direct lookup in active schema (fast, avoids global StructureAssistant scan)
                        if (selectedObject instanceof DBSSchema activeSchema) {
                            DBSObject child = activeSchema.getChild(monitor, transformedName);
                            if (child != null) {
                                objs = List.of(child);
                            }
                        }
                        // 2. Direct lookup in public visibility scopes (e.g. Oracle PUBLIC schema in memory)
                        if (objs.isEmpty() && scopeProvider != null) {
                            for (DBSObjectContainer scope : scopeProvider.getPublicScopes(monitor)) {
                                if (scope != null) {
                                    DBSObject child = scope.getChild(monitor, transformedName);
                                    if (child != null) {
                                        objs = List.of(child);
                                        break;
                                    }
                                }
                            }
                        }
                        if (objs.isEmpty()) {
                            DBSObject publicSchemaObj = container.getChild(monitor, "PUBLIC");
                            if (publicSchemaObj instanceof DBSObjectContainer publicContainer) {
                                DBSObject child = publicContainer.getChild(monitor, transformedName);
                                if (child != null) {
                                    objs = List.of(child);
                                }
                            }
                        }
                    }
                } catch (DBException e) {
                    log.debug("Failed to resolve object in active/public scopes: " + e.getMessage());
                }
            }

            // Fallback to FQN search for multi-part names or objects outside active/public scopes
            if (objs.isEmpty()) {
                objs = SQLSearchUtils.findObjectsByFQN(
                    monitor,
                    container,
                    this.executionContext,
                    objectName,
                    false,
                    this.identifierDetector,
                    this.validateFunctions
                );
            }

            // Resolve synonym/alias targets (e.g. OracleSynonym -> OracleTable / OracleView)
            if (!objs.isEmpty()) {
                List<DBSObject> resolvedObjs = new ArrayList<>(objs.size());
                for (DBSObject obj : objs) {
                    if (obj instanceof DBSAlias alias) {
                        try {
                            DBSObject target = alias.getTargetObject(monitor);
                            if (target != null) {
                                resolvedObjs.add(target);
                                continue;
                            }
                        } catch (DBException e) {
                            log.debug("Failed to resolve synonym target object: " + e.getMessage());
                        }
                    }
                    resolvedObjs.add(obj);
                }
                return resolvedObjs;
            }
            return objs;
        } else {
            throw new UnsupportedOperationException(
                "Semantic analyser should never be used for databases, which doesn't support table lookup");
        }
    }

    @Nullable
    @Override
    public SQLQueryResultPseudoColumn resolveGlobalPseudoColumn(@NotNull String name) {
        return this.globalPseudoColumnsByCanonicalName.get(name);
    }
}

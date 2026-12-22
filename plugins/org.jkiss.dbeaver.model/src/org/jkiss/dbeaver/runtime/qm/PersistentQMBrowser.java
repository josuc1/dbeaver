package org.jkiss.dbeaver.runtime.qm;

import org.h2.Driver;
import org.jkiss.code.NotNull;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.exec.DBCExecutionPurpose;
import org.jkiss.dbeaver.model.qm.*;
import org.jkiss.dbeaver.model.qm.filters.QMCursorFilter;
import org.jkiss.dbeaver.model.qm.meta.*;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.utils.GeneralUtils;
import org.jkiss.utils.ArrayUtils;
import org.jkiss.utils.CommonUtils;

import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public class PersistentQMBrowser implements QMMetaListener, QMEventBrowser {

    private static final Log log = Log.getLog(PersistentQMBrowser.class);
    private final String jdbcUrl;
    private final Driver h2Driver;

    public PersistentQMBrowser() {
        Path dbPath = GeneralUtils.getMetadataFolder().resolve("custom_qmdb");
        this.jdbcUrl = "jdbc:h2:" + dbPath.toAbsolutePath() + ";AUTO_SERVER=TRUE";
        this.h2Driver = Driver.load();
        initSchema();
    }

    private Connection openConnection() throws SQLException {
        return h2Driver.connect(jdbcUrl, new Properties());
    }

    private void initSchema() {
        String sql = """
            CREATE TABLE IF NOT EXISTS QM_HISTORY (
                ID IDENTITY PRIMARY KEY,
                OPEN_TIME BIGINT NOT NULL,
                CLOSE_TIME BIGINT NOT NULL,
                FETCH_BEGIN_TIME BIGINT,
                FETCH_END_TIME BIGINT,
                CONTAINER_ID VARCHAR(255),
                CONTAINER_NAME VARCHAR(255),
                DRIVER_ID VARCHAR(255),
                CONTEXT_NAME VARCHAR(255),
                PURPOSE VARCHAR(64),
                QUERY_TEXT CLOB,
                FETCH_ROWS BIGINT,
                UPDATE_ROWS BIGINT,
                ERROR_CODE INT,
                ERROR_MSG VARCHAR(2048),
                TRANSACTIONAL BOOLEAN,
                SCHEMA_NAME VARCHAR(255),
                CATALOG_NAME VARCHAR(255)
            )
            """;
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            // Ensure columns exist if upgrading from the earlier table schema
            stmt.execute("ALTER TABLE QM_HISTORY ADD COLUMN IF NOT EXISTS CONTAINER_ID VARCHAR(255)");
            stmt.execute("ALTER TABLE QM_HISTORY ADD COLUMN IF NOT EXISTS DRIVER_ID VARCHAR(255)");
            stmt.execute("ALTER TABLE QM_HISTORY ADD COLUMN IF NOT EXISTS CONTEXT_NAME VARCHAR(255)");
        } catch (SQLException e) {
            log.error("Failed to initialize custom QM H2 database", e);
        }
    }

    @Override
    public synchronized void metaInfoChanged(@NotNull DBRProgressMonitor monitor, @NotNull List<QMMetaEvent> events) {
        String insertSql = """
            INSERT INTO QM_HISTORY (
                OPEN_TIME, CLOSE_TIME, FETCH_BEGIN_TIME, FETCH_END_TIME,
                CONTAINER_ID, CONTAINER_NAME, DRIVER_ID, CONTEXT_NAME,
                PURPOSE, QUERY_TEXT, FETCH_ROWS, UPDATE_ROWS,
                ERROR_CODE, ERROR_MSG, TRANSACTIONAL, SCHEMA_NAME, CATALOG_NAME
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(insertSql)) {

            boolean hasRows = false;
            for (QMMetaEvent event : events) {
                if (event.getObject() instanceof QMMStatementExecuteInfo exec && event.getAction() == QMEventAction.END) {
                    QMMStatementInfo stmtInfo = exec.getStatement();
                    QMMConnectionInfo connInfo = (stmtInfo != null) ? stmtInfo.getConnection() : null;

                    String containerId = (connInfo != null) ? connInfo.getContainerId() : "";
                    String containerName = (connInfo != null) ? connInfo.getContainerName() : "";
                    String driverId = (connInfo != null) ? connInfo.getDriverId() : "";
                    String contextName = (connInfo != null) ? connInfo.getContextName() : "";
                    String purpose = (stmtInfo != null && stmtInfo.getPurpose() != null)
                        ? stmtInfo.getPurpose().name() : DBCExecutionPurpose.USER.name();

                    ps.setLong(1, exec.getOpenTime());
                    ps.setLong(2, exec.getCloseTime());
                    ps.setLong(3, exec.getFetchBeginTime());
                    ps.setLong(4, exec.getFetchEndTime());
                    ps.setString(5, containerId);
                    ps.setString(6, containerName);
                    ps.setString(7, driverId);
                    ps.setString(8, contextName);
                    ps.setString(9, purpose);
                    ps.setString(10, exec.getQueryString());
                    ps.setLong(11, exec.getFetchRowCount());
                    ps.setLong(12, exec.getUpdateRowCount());
                    ps.setInt(13, exec.getErrorCode());
                    ps.setString(14, exec.getErrorMessage());
                    ps.setBoolean(15, exec.isTransactional());
                    ps.setString(16, exec.getSchema());
                    ps.setString(17, exec.getCatalog());
                    ps.addBatch();
                    hasRows = true;
                }
            }
            if (hasRows) {
                ps.executeBatch();
            }
        } catch (SQLException e) {
            log.error("Failed to persist QM events to H2", e);
        }
    }

    @NotNull
    @Override
    public QMEventCursor getQueryHistoryCursor(@NotNull QMCursorFilter cursorFilter) throws DBException {
        List<QMMetaEvent> results = new ArrayList<>();
        var criteria = cursorFilter.getCriteria();
        var filter = cursorFilter.getFilter();

        QMObjectType[] objectTypes = criteria.getObjectTypes();
        if (objectTypes != null && !ArrayUtils.contains(objectTypes, QMObjectType.query)) {
            return new QMUtils.ListCursorImpl(results);
        }

        DBCExecutionPurpose[] queryTypes = criteria.getQueryTypes();
        if (queryTypes != null && queryTypes.length == 0) {
            return new QMUtils.ListCursorImpl(results);
        }

        StringBuilder sql = new StringBuilder("SELECT * FROM QM_HISTORY WHERE 1=1");
        List<Object> params = new ArrayList<>();

        String search = criteria.getSearchString();
        if (!CommonUtils.isEmpty(search)) {
            sql.append(" AND LOWER(QUERY_TEXT) LIKE ?");
            params.add("%" + search.toLowerCase() + "%");
        }

        if (queryTypes != null) {
            sql.append(" AND PURPOSE IN (");
            for (int i = 0; i < queryTypes.length; i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append("?");
                params.add(queryTypes[i].name());
            }
            sql.append(")");
        }

        sql.append(" ORDER BY OPEN_TIME DESC, ID DESC LIMIT 5000");

        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {

            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long openTime = rs.getLong("OPEN_TIME");
                    long closeTime = rs.getLong("CLOSE_TIME");
                    long fetchBegin = rs.getLong("FETCH_BEGIN_TIME");
                    long fetchEnd = rs.getLong("FETCH_END_TIME");
                    String containerId = CommonUtils.notEmpty(rs.getString("CONTAINER_ID"));
                    String containerName = CommonUtils.notEmpty(rs.getString("CONTAINER_NAME"));
                    String driverId = CommonUtils.notEmpty(rs.getString("DRIVER_ID"));
                    String contextName = CommonUtils.notEmpty(rs.getString("CONTEXT_NAME"));
                    String purposeStr = rs.getString("PURPOSE");
                    String queryText = rs.getString("QUERY_TEXT");
                    long fetchRows = rs.getLong("FETCH_ROWS");
                    int errorCode = rs.getInt("ERROR_CODE");
                    String errorMsg = rs.getString("ERROR_MSG");
                    boolean transactional = rs.getBoolean("TRANSACTIONAL");
                    String schema = rs.getString("SCHEMA_NAME");
                    String catalog = rs.getString("CATALOG_NAME");

                    DBCExecutionPurpose purpose = CommonUtils.valueOf(
                        DBCExecutionPurpose.class, purposeStr, DBCExecutionPurpose.USER
                    );

                    QMMConnectionInfo connInfo = QMMConnectionInfo.builder()
                        .setOpenTime(openTime)
                        .setCloseTime(closeTime)
                        .setContainerId(containerId)
                        .setContainerName(containerName)
                        .setDriverId(driverId)
                        .setContextName(contextName)
                        .setTransactional(transactional)
                        .build();

                    QMMStatementInfo stmtInfo = new QMMStatementInfo(openTime, closeTime, connInfo, purpose);
                    QMMStatementExecuteInfo execInfo = new QMMStatementExecuteInfo(
                        openTime, closeTime, stmtInfo, queryText,
                        fetchRows, errorCode, errorMsg,
                        fetchBegin, fetchEnd, transactional, schema, catalog
                    );

                    QMMetaEvent metaEvent = new QMMetaEvent(execInfo, QMEventAction.END, closeTime, containerName);
                    if (filter == null || filter.accept(metaEvent)) {
                        results.add(metaEvent);
                    }
                }
            }
        } catch (SQLException e) {
            throw new DBException("Error reading custom QM history", e);
        }

        return new QMUtils.ListCursorImpl(results);
    }
}

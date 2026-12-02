package local.watchdog;

import java.sql.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

@Repository
class MonitorDatabase {
    private final String url;
    private final String user;
    private final String password;

    MonitorDatabase(@Value("${monitor.database-url}") String url,
                    @Value("${monitor.database-user}") String user,
                    @Value("${monitor.database-password}") String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    List<Map<String, Object>> projects(String name) throws SQLException {
        return query("""
                SELECT P_ID AS pId, P_Name AS pName, P_Address AS pAddress,
                       P_Longitude AS pLongitude, P_Latitude AS pLatitude,
                       P_Actual_Start_Time AS pActualStartTime, P_Plan_Start_Date AS pPlanStartDate,
                       P_Create_Time AS pCreateTime
                FROM pre_project
                WHERE (? = '' OR LOCATE(?, P_Name) > 0)
                ORDER BY EXISTS (SELECT 1 FROM smart_site_camera c
                     WHERE c.P_Id = pre_project.P_ID AND c.Ssc_State = 1
                       AND c.Ssc_Serial <> '' AND c.Ssc_Secret <> '') DESC,
                     P_Name, P_ID
                """, name, name);
    }

    List<Map<String, Object>> cameras(String projectId) throws SQLException {
        return query("""
                SELECT Ssc_Id AS sscId, Ssc_Name AS sscName, Ssc_Position AS sscPosition,
                       Ssc_Kind AS sscKind, (COALESCE(Ssc_Playback_Address, '') <> '') AS playbackOnly,
                       CASE WHEN Ssc_State = 1 AND Ssc_Kind = '11' AND Ssc_Serial <> ''
                                 AND Ssc_Key <> '' AND Ssc_Secret <> '' THEN 1 ELSE 0 END AS sscState
                FROM smart_site_camera
                WHERE P_Id = ? AND Ssc_State = 1
                ORDER BY sscState DESC, Ssc_Number IS NULL, Ssc_Number, Ssc_Id
                """, projectId);
    }

    Camera camera(String id, String projectId) throws SQLException {
        List<Map<String, Object>> rows = query("""
                SELECT Ssc_Id, Ssc_Serial, Ssc_Channel_No, Ssc_Key, Ssc_Secret, Ssc_Playback_Address
                FROM smart_site_camera
                WHERE Ssc_Id = ? AND (? = '' OR P_Id = ?)
                  AND Ssc_State = 1 AND Ssc_Kind = '11'
                  AND Ssc_Serial <> '' AND Ssc_Key <> '' AND Ssc_Secret <> ''
                """, id, projectId, projectId);
        if (rows.isEmpty()) {
            return null;
        }
        return configuration(rows.get(0));
    }

    List<Camera> configuredCameras(String projectId) throws SQLException {
        return query("""
                SELECT Ssc_Id, Ssc_Serial, Ssc_Channel_No, Ssc_Key, Ssc_Secret, Ssc_Playback_Address
                FROM smart_site_camera
                WHERE P_Id = ? AND Ssc_State = 1 AND Ssc_Kind = '11'
                  AND Ssc_Serial <> '' AND Ssc_Key <> '' AND Ssc_Secret <> ''
                """, projectId).stream().map(MonitorDatabase::configuration).toList();
    }

    private static Camera configuration(Map<String, Object> row) {
        String channel = (String) row.get("Ssc_Channel_No");
        return new Camera((String) row.get("Ssc_Id"), (String) row.get("Ssc_Serial"), channel == null || channel.isBlank() ? "1" : channel,
                          (String) row.get("Ssc_Key"), (String) row.get("Ssc_Secret"), (String) row.get("Ssc_Playback_Address"));
    }

    boolean ready() throws SQLException {
        return !query("SELECT 1 FROM pre_project LIMIT 1").isEmpty();
    }

    private List<Map<String, Object>> query(String sql, String... parameters) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                ResultSetMetaData columns = rows.getMetaData();
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columns.getColumnCount(); i++) {
                        row.put(columns.getColumnLabel(i), rows.getObject(i));
                    }
                    result.add(row);
                }
                return result;
            }
        }
    }

    record Camera(String id, String serial, String channel, String appKey, String appSecret, String playbackUrl) {
        boolean hasRecording() { return playbackUrl != null && !playbackUrl.isBlank(); }

        @Override
        public String toString() {
            return "Camera[configuration redacted]";
        }
    }
}
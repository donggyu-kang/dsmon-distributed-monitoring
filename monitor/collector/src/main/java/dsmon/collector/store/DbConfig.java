package dsmon.collector.store;

import java.io.File;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * One shared SQLite connection; every access is serialized by the
 * store's dblock, so a single connection is both sufficient and required for WAL write ordering.
 */
@Configuration
public class DbConfig {
    @Bean(destroyMethod = "destroy")
    public DataSource dataSource() {
        File parent = new File(Store.DB_PATH).getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + Store.DB_PATH, true);
        ds.setDriverClassName("org.sqlite.JDBC");
        return ds;
    }
}

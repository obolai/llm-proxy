package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.UsageRepository;
import llm.control.meter.StreamRedisReader;
import llm.control.meter.UsageConsumer;
import llm.log.Log;
import llm.log.StartupFailures;

import java.io.IOException;

/**
 * The control-plane process: applies the Postgres schema, then serves the
 * admin API over it — teams, virtual keys, the audit trail, usage — while
 * one background loop drains the usage-event stream into the ledger.
 */
public final class AdminMain {

    public static void main(String[] args) throws Exception {
        StartupFailures failures = new StartupFailures("admin");
        Log log = failures.loggerFor(System.getenv("LOG_LEVEL"));
        AdminConfig config = AdminConfig.load(System.getenv(), log, failures);
        Database db = new Database(config.dbUrl(), config.dbUser(), config.dbPassword());
        try {
            new Migrations(db).run();
        } catch (RuntimeException e) {
            throw failures.fail("schema migrations failed", e);
        }
        byte[] panelShell = PanelAsset.loadOrFail(failures);
        AdminServer server;
        try {
            server = new AdminServer(config.port(), config.adminToken(),
                    new TeamRepository(db), new KeyRepository(db), new AuditRepository(db),
                    new UsageRepository(db), log, panelShell);
        } catch (IOException e) {
            throw failures.fail("cannot bind port " + config.port(), e);
        }
        startUsageConsumer(config, db, log);
        log.info("listening", "port", config.port());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    /**
     * One ledger consumer on its own virtual thread. The loop survives every
     * failure it can meet, so the process outlives Redis and Postgres
     * outages; only something fatal escapes it, and that is one ERROR line
     * rather than a stopped control plane.
     */
    private static void startUsageConsumer(AdminConfig config, Database db, Log log) {
        UsageConsumer consumer = new UsageConsumer(db,
                new StreamRedisReader(config.redisHost(), config.redisPort()), log);
        Thread.ofVirtual().name("usage-consumer").start(() -> {
            try {
                consumer.run();
            } catch (Throwable fatal) {
                log.error("usage_consumer_died", fatal);
            }
        });
    }
}

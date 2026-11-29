package com.yfctransport.identity;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class LoginProtection {
  static final int PER_IP_LIMIT = 5;
  static final int GLOBAL_USERNAME_LIMIT = 25;
  static final int WINDOW_MINUTES = 15;
  private final JdbcTemplate db;
  private final Clock clock;

  LoginProtection(JdbcTemplate db, Clock clock) {
    this.db = db;
    this.clock = clock;
  }

  private String name(String username) {
    return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
  }

  private String normalizeIp(String clientIp) {
    if (clientIp == null || clientIp.isBlank()) return "unknown";
    String trimmed = clientIp.strip().toLowerCase(Locale.ROOT);
    return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
  }

  boolean locked(String username, String clientIp) {
    String key = name(username);
    if (key.isBlank()) return false;
    String ip = normalizeIp(clientIp);
    Instant since = clock.instant().minusSeconds(WINDOW_MINUTES * 60L);
    var sinceTs = java.sql.Timestamp.from(since);
    Integer ipCount =
        db.queryForObject(
            "select count(*) from login_failures where username=? and client_ip=? and failed_at>=?",
            Integer.class,
            key,
            ip,
            sinceTs);
    if (ipCount != null && ipCount >= PER_IP_LIMIT) {
      return true;
    }
    Integer globalCount =
        db.queryForObject(
            "select count(*) from login_failures where username=? and failed_at>=?",
            Integer.class,
            key,
            sinceTs);
    return globalCount != null && globalCount >= GLOBAL_USERNAME_LIMIT;
  }

  void failed(String username, String clientIp) {
    String key = name(username);
    if (key.isBlank() || key.length() > 80) return;
    String ip = normalizeIp(clientIp);
    Instant now = clock.instant();
    Instant cutoff = now.minusSeconds(WINDOW_MINUTES * 60L);
    db.update("delete from login_failures where failed_at<?", java.sql.Timestamp.from(cutoff));
    db.update(
        "insert into login_failures(username,client_ip,failed_at) values(?,?,?)",
        key,
        ip,
        java.sql.Timestamp.from(now));
  }

  void succeeded(String username, String clientIp) {
    String key = name(username);
    if (key.isBlank()) return;
    String ip = normalizeIp(clientIp);
    db.update("delete from login_failures where username=? and client_ip=?", key, ip);
  }
}

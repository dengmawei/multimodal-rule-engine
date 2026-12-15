package io.gewu.platform.packages.admission.security;

import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.admission.AdmissionException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** Explicitly isolated test realm. Opaque high-entropy credentials; no default account or admin. */
public final class TestIdentityRealm {
  public record Account(
      String actorId,
      boolean service,
      String tokenHash,
      Instant expiresAt,
      Map<Scope, Set<Permission>> grants) {
    public Account {
      new Identity(actorId);
      if (tokenHash == null || !tokenHash.matches("[0-9a-f]{64}"))
        throw new IllegalArgumentException("invalid credential hash");
      Objects.requireNonNull(expiresAt);
      var copy = new HashMap<Scope, Set<Permission>>();
      grants.forEach((s, p) -> copy.put(s, Set.copyOf(p)));
      grants = Map.copyOf(copy);
    }

    @Override
    public String toString() {
      return "Account[actorId=" + actorId + ",service=" + service + "]";
    }
  }

  public record Authentication(Account user, Account service) {
    public String actorId() {
      return user.actorId();
    }

    public String serviceActor() {
      return service == null ? null : service.actorId();
    }

    public void assertActor(String supplied) {
      if (!actorId().equals(supplied)) throw AdmissionException.forbidden();
    }

    public Scope require(String space, Permission permission, Instant now) {
      if (!now.isBefore(user.expiresAt())
          || (service != null && !now.isBefore(service.expiresAt())))
        throw new AdmissionException("IDENTITY_EXPIRED", 401);
      Scope scope =
          user.grants().keySet().stream()
              .filter(s -> s.spaceId().equals(space))
              .findFirst()
              .orElseThrow(AdmissionException::forbidden);
      if (!user.grants().get(scope).contains(permission)) throw AdmissionException.forbidden();
      if (service != null
          && !service.grants().getOrDefault(scope, Set.of()).contains(Permission.DELEGATE))
        throw AdmissionException.forbidden();
      return scope;
    }
  }

  private final List<Account> accounts;

  public TestIdentityRealm(Collection<Account> accounts) {
    this.accounts = List.copyOf(accounts);
    if (this.accounts.isEmpty() || this.accounts.size() > 128)
      throw new IllegalArgumentException("bounded explicit accounts required");
    if (this.accounts.stream().map(Account::actorId).distinct().count() != this.accounts.size()
        || this.accounts.stream().map(Account::tokenHash).distinct().count()
            != this.accounts.size())
      throw new IllegalArgumentException("duplicate identity or credential");
  }

  public Authentication authenticate(String bearer, String serviceBearer, Instant now) {
    var user = find(bearer, now);
    if (user.service()) throw AdmissionException.forbidden();
    Account service = serviceBearer == null ? null : find(serviceBearer, now);
    if (service != null && !service.service()) throw AdmissionException.forbidden();
    return new Authentication(user, service);
  }

  /** Verified service-only cleanup; not a user impersonation or new-grant capability. */
  public Account authenticateService(String bearer, Instant now) {
    var service = find(bearer, now);
    if (!service.service()) throw AdmissionException.forbidden();
    return service;
  }

  /**
   * Re-check current loaded policy for an already authenticated narrow resource grant. The caller
   * must verify its resource credential first; actor identities come from the durable grant only.
   */
  public Scope requireDelegatedGrant(String userId, String serviceId, String space, Instant now) {
    Account user = accounts.stream().filter(a -> a.actorId().equals(userId) && !a.service())
        .findFirst().orElseThrow(AdmissionException::forbidden);
    Account service = accounts.stream().filter(a -> a.actorId().equals(serviceId) && a.service())
        .findFirst().orElseThrow(AdmissionException::forbidden);
    return new Authentication(user, service).require(space, Permission.READ, now);
  }

  private Account find(String header, Instant now) {
    if (header == null
        || !header.startsWith("Bearer ")
        || header.length() > 512
        || header.length() < 39) throw new AdmissionException("UNAUTHENTICATED", 401);
    byte[] supplied = HexFormat.of().parseHex(hash(header.substring(7)));
    Account found = null;
    for (Account a : accounts)
      if (MessageDigest.isEqual(supplied, HexFormat.of().parseHex(a.tokenHash()))) found = a;
    if (found == null || !now.isBefore(found.expiresAt()))
      throw new AdmissionException("UNAUTHENTICATED", 401);
    return found;
  }

  public static String hash(String token) {
    return PackageDigest.ofBytes(token.getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }

  public static TestIdentityRealm load(Path path) throws IOException {
    if (Files.size(path) > 65536) throw new IOException("identity configuration too large");
    var p = new Properties();
    try (var r = Files.newBufferedReader(path)) {
      p.load(r);
    }
    if (!"ISOLATED_TEST".equals(p.getProperty("mode")))
      throw new IOException("isolated identity mode required");
    var all = new ArrayList<Account>();
    for (String id : p.getProperty("accounts", "").split(",")) {
      new Identity(id);
      String prefix = "account." + id + ".";
      var grants = new HashMap<Scope, Set<Permission>>();
      int count = Integer.parseInt(p.getProperty(prefix + "grantCount", "0"));
      if (count < 1 || count > 32) throw new IOException("bounded explicit grants required");
      for (int i = 0; i < count; i++) {
        String g = prefix + "grant." + i + ".";
        Scope scope = new Scope(p.getProperty(g + "tenant"), p.getProperty(g + "org"));
        var permissions = EnumSet.noneOf(Permission.class);
        for (String v : p.getProperty(g + "permissions", "").split(","))
          permissions.add(Permission.valueOf(v));
        if (grants.put(scope, permissions) != null)
          throw new IOException("duplicate organization grant");
      }
      all.add(
          new Account(
              id,
              Boolean.parseBoolean(p.getProperty(prefix + "service", "false")),
              p.getProperty(prefix + "tokenHash"),
              Instant.parse(p.getProperty(prefix + "expiresAt")),
              grants));
    }
    return new TestIdentityRealm(all);
  }
}

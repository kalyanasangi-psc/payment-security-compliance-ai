package com.psc.core.commoncontrols.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The control library in use (platform data) and the links between assessments (RLS). */
@Component
public class ControlStore {

  /** Which requirement of which pack versions belongs to a control. */
  public record Mapping(
      UUID libraryVersionId,
      String controlId,
      String title,
      String packId,
      String packVersions,
      String requirementId) {}

  /** An assessment with its product and environment. */
  public record Place(UUID assessmentId, String name, UUID productId, UUID environmentId) {}

  private final TenantJdbc jdbc;

  ControlStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Boolean> sample() {
    return jdbc.sql("SELECT sample FROM control_library_version WHERE state = 'published'")
        .query(Boolean.class)
        .optional();
  }

  public List<Mapping> mappings() {
    return jdbc.sql(
            "SELECT l.id, m.control_id, m.control_title, m.pack_id, m.pack_versions, m.requirement_id"
                + " FROM control_mapping m JOIN control_library_version l"
                + "   ON l.id = m.library_version_id AND l.state = 'published'"
                + " ORDER BY m.control_id, m.pack_id, m.requirement_id")
        .query((rs, n) ->
            new Mapping(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6)))
        .list();
  }

  /** What controls are called in a version of the library, also one that is no longer in use. */
  public List<String> titles(UUID libraryVersionId, List<String> controlIds) {
    return jdbc.sql(
            "SELECT DISTINCT control_title FROM control_mapping WHERE library_version_id = :l"
                + " AND control_id = ANY (CAST(:c AS text[])) ORDER BY 1")
        .param("l", libraryVersionId)
        .param("c", controlIds.toArray(String[]::new))
        .query(String.class)
        .list();
  }

  public List<UUID> linked(UUID assessmentId) {
    return jdbc.sql(
            "SELECT CASE WHEN first_id = :a THEN second_id ELSE first_id END FROM assessment_link"
                + " WHERE first_id = :a OR second_id = :a ORDER BY created_at, 1")
        .param("a", assessmentId)
        .query(UUID.class)
        .list();
  }

  public Optional<Place> place(UUID assessmentId) {
    return jdbc.sql("SELECT id, name, product_id, environment_id FROM assessment WHERE id = :a")
        .param("a", assessmentId)
        .query((rs, n) ->
            new Place(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class)))
        .optional();
  }

  /** The other assessments of the same product and environment, the latest 100. */
  public List<Place> beside(Place place) {
    return jdbc.sql(
            "SELECT id, name, product_id, environment_id FROM assessment WHERE product_id = :p"
                + " AND environment_id = :e AND id <> :a ORDER BY created_at DESC, id LIMIT 100")
        .param("p", place.productId())
        .param("e", place.environmentId())
        .param("a", place.assessmentId())
        .query((rs, n) ->
            new Place(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class)))
        .list();
  }

  /** False when they were linked already. */
  public boolean link(UUID one, UUID other, UUID by) {
    return jdbc.sql(
                "INSERT INTO assessment_link (tenant_id, first_id, second_id, created_by)"
                    + " VALUES (:t, least(:a, :b), greatest(:a, :b), :u) ON CONFLICT DO NOTHING")
            .param("t", TenantContextHolder.require().tenantId())
            .param("a", one)
            .param("b", other)
            .param("u", by)
            .update()
        == 1;
  }

  public boolean unlink(UUID one, UUID other) {
    return jdbc.sql(
                "DELETE FROM assessment_link WHERE first_id = least(:a, :b)"
                    + " AND second_id = greatest(:a, :b)")
            .param("a", one)
            .param("b", other)
            .update()
        == 1;
  }
}

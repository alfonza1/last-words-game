package com.deadkeys.persistence.repository;

import com.deadkeys.persistence.entity.ProfileEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface ProfileRepository extends JpaRepository<ProfileEntity, String> {
  /** All profiles whose display name matches, ignoring case — for uniqueness checks. */
  List<ProfileEntity> findByNameIgnoreCase(String name);

  /**
   * Load a profile and hold its row lock until the surrounding transaction ends, so
   * every other writer of the same profile waits and then sees this one's result.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select p from ProfileEntity p where p.id = :id")
  Optional<ProfileEntity> findByIdForUpdate(@Param("id") String id);

  /**
   * Add a new row, failing if the id already exists. {@code save} would instead
   * overwrite a profile that another request created a moment earlier.
   */
  @Modifying
  @Transactional
  @Query("insert into ProfileEntity (id, name, email, json) values (:id, :name, :email, :json)")
  void insert(
      @Param("id") String id,
      @Param("name") String name,
      @Param("email") String email,
      @Param("json") String json);
}

package com.rutau.repository;

import com.rutau.model.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByName(String name);

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    boolean existsByName(String name);

    // Asistente: buscar a una persona por parte de su nombre (para reportar o ver su reputación)
    List<User> findByFullNameContainingIgnoreCase(String fullName);
}
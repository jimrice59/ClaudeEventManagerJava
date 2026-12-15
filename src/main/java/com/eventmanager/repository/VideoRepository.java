package com.eventmanager.repository;

import com.eventmanager.model.Video;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VideoRepository extends JpaRepository<Video, Long> {
  Optional<Video> findByUrl(String url);
}

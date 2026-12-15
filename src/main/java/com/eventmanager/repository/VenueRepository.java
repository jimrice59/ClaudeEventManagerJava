package com.eventmanager.repository;

import com.eventmanager.model.Venue;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VenueRepository extends JpaRepository<Venue, Long> {
  List<Venue> findByCityIgnoreCase(String city);

  List<Venue> findByCapacityGreaterThanEqual(Integer minCapacity);
}

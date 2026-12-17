package com.eventmanager.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

class PagedResponseTest {

  @Test
  void of_mapsTheContentAndCopiesThePageMetadata() {
    Page<Integer> source = new PageImpl<>(List.of(3, 4), PageRequest.of(1, 2), 5);

    PagedResponse<String> response = PagedResponse.of(source, i -> "#" + i);

    assertThat(response.getContent()).containsExactly("#3", "#4");
    assertThat(response.getPage()).isEqualTo(1);
    assertThat(response.getSize()).isEqualTo(2);
    assertThat(response.getTotalElements()).isEqualTo(5);
    assertThat(response.getTotalPages()).isEqualTo(3);
    assertThat(response.isLast()).isFalse();
  }

  @Test
  void of_lastPage_isMarkedLast() {
    Page<Integer> source = new PageImpl<>(List.of(5), PageRequest.of(2, 2), 5);

    assertThat(PagedResponse.of(source, i -> i).isLast()).isTrue();
  }

  @Test
  void of_emptyPage_hasNoContentAndIsLast() {
    Page<Integer> source = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0);

    PagedResponse<Integer> response = PagedResponse.of(source, i -> i);

    assertThat(response.getContent()).isEmpty();
    assertThat(response.getTotalElements()).isZero();
    assertThat(response.isLast()).isTrue();
  }
}

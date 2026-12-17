package com.eventmanager.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;

class WebAuthControllerTest {

  private final WebAuthController controller = new WebAuthController();

  @Test
  void loginPage_plain_hasNoMessages() {
    ExtendedModelMap model = new ExtendedModelMap();

    assertThat(controller.loginPage(null, null, model)).isEqualTo("login");
    assertThat(model).isEmpty();
  }

  @Test
  void loginPage_afterFailedLogin_showsAnError() {
    ExtendedModelMap model = new ExtendedModelMap();

    controller.loginPage("", null, model);

    assertThat(model.get("error")).isEqualTo("Invalid username or password.");
    assertThat(model.get("message")).isNull();
  }

  @Test
  void loginPage_afterLogout_showsAMessage() {
    ExtendedModelMap model = new ExtendedModelMap();

    controller.loginPage(null, "", model);

    assertThat(model.get("message")).isEqualTo("You have been logged out.");
    assertThat(model.get("error")).isNull();
  }

  @Test
  void home_redirectsToTheEventList() {
    assertThat(controller.home()).isEqualTo("redirect:/ui/events");
  }
}

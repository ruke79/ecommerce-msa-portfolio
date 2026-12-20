package com.project.userservice.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;

import com.project.userservice.security.request.AddressRequest;
import com.project.userservice.service.AddressService;

/** 없거나 남의 배송지는 어느 길이든 404 다. [JA] ない · 他人の配送先は、どの経路でも 404。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("배송지 — 남의 것은 404")
class AddressNotFoundTest {

    private static final UserDetails ME = new User("me@example.com", "x", List.of());

    @Mock private AddressService addressService;
    @InjectMocks private UserController controller;

    @Test
    @DisplayName("수정 — 예전에는 403")
    void update() {
        when(addressService.updateShippingAddress(any(), any(), any())).thenThrow(new NoSuchElementException("없음"));
        assertThat(controller.updateShippingAddress("5", new AddressRequest(), ME).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("삭제 — 예전에는 400")
    void delete() {
        doThrow(new NoSuchElementException("없음")).when(addressService).deleteShippingAddress(any(), any());
        assertThat(controller.deleteShippingAddresses("5", ME).getStatusCode().value()).isEqualTo(404);
    }
}

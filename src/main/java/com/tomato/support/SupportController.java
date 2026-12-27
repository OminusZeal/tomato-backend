package com.tomato.support;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

import static com.tomato.support.SupportDtos.*;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(
            SupportService supportService
    ) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    public Response ask(
            @RequestBody Request request,
            Authentication auth
    ) {

        return supportService.ask(request, auth);
    }

    @GetMapping("/delays")
    public List<DelayView> delays(
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset,
            Authentication auth
    ) {

        return supportService.delays(
                limit,
                offset,
                auth
        );
    }
}
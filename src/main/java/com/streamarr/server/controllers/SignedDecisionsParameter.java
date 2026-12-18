package com.streamarr.server.controllers;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Documents the stream session's signed decisions on every endpoint in a controller. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Parameter(
    name = "signedDecisions",
    in = ParameterIn.PATH,
    required = true,
    description = "The stream session's signed decisions, which the server hands out in each URL",
    schema = @Schema(type = "string"))
@interface SignedDecisionsParameter {}

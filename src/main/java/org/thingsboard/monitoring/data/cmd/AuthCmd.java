/**
 * Copyright © 2016-2026 The Thingsboard Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.monitoring.data.cmd;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

// NON_NULL: a pre-4.4 server may reject the unknown "apiKey" property even when it's null
@JsonInclude(JsonInclude.Include.NON_NULL)
@Data
public class AuthCmd {

    private int cmdId;
    private String token;
    private String apiKey;

    public static AuthCmd token(String token) {
        AuthCmd cmd = new AuthCmd();
        cmd.setToken(token);
        return cmd;
    }

    public static AuthCmd apiKey(String apiKey) {
        AuthCmd cmd = new AuthCmd();
        cmd.setApiKey(apiKey);
        return cmd;
    }

}

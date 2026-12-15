/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.config;

import java.lang.reflect.Method;
import org.aopalliance.intercept.MethodInterceptor;
import org.apache.fineract.office.service.OfficeOperationalGuard;
import org.apache.fineract.organisation.teller.service.TellerWritePlatformService;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;

@Configuration(proxyBeanMethods = false)
public class NativeTellerPostingConfig {

  @Bean
  @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
  static Advisor nativeTellerPostingAdvisor(ObjectProvider<OfficeOperationalGuard> guard) {
    var posting =
        new StaticMethodMatcherPointcut() {
          @Override
          public boolean matches(Method method, Class<?> targetClass) {
            return method.getName().equals("allocateCashToCashier")
                || method.getName().equals("settleCashFromCashier");
          }
        };
    posting.setClassFilter(TellerWritePlatformService.class::isAssignableFrom);
    return new DefaultPointcutAdvisor(
        posting, (MethodInterceptor) call -> guard.getObject().guardNativeCashMovement(call));
  }
}

package xyz.tcheeric.payment.adapter.core.model.repository;

import org.springframework.data.repository.CrudRepository;
import xyz.tcheeric.payment.adapter.core.model.entity.stripe.StripeChargeAuthentication;

/** Keyed by PaymentIntent id ({@code pi_...}). payment-adapter#352. */
public interface StripeChargeAuthenticationRepository extends CrudRepository<StripeChargeAuthentication, String> {}

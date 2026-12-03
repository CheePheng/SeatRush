package dev.seatrush.engine.queue;

/**
 * The chi-squared distribution's upper tail, for the shuffle test: P(X >= x) for X with {@code k}
 * degrees of freedom, which is the regularized upper incomplete gamma function Q(k/2, x/2). Computed
 * with its series below a + 1 and its continued fraction above (the usual pair, as in Numerical
 * Recipes, 6.2), and the Lanczos approximation of log Gamma. {@code ShowQueueTests} checks it
 * against values that can be worked out by hand.
 */
final class ChiSquared {

	private static final double EPSILON = 1e-15;

	private static final double TINY = 1e-300;

	private static final int MAX_ITERATIONS = 10_000;

	private static final double[] LANCZOS = { 0.99999999999980993, 676.5203681218851, -1259.1392167224028,
			771.32342877765313, -176.61502916214059, 12.507343278686905, -0.13857109526572012,
			9.9843695780195716e-6, 1.5056327351493116e-7 };

	private ChiSquared() {
	}

	/** P(X >= chiSquared) with {@code degreesOfFreedom} degrees of freedom. */
	static double pValue(double chiSquared, int degreesOfFreedom) {
		return upperRegularizedGamma(degreesOfFreedom / 2.0, chiSquared / 2.0);
	}

	/** Q(a, x) = Gamma(a, x) / Gamma(a). */
	static double upperRegularizedGamma(double a, double x) {
		if (x <= 0) {
			return 1;
		}
		if (x < a + 1) {
			return 1 - lowerSeries(a, x);
		}
		return upperContinuedFraction(a, x);
	}

	private static double lowerSeries(double a, double x) {
		double term = 1 / a;
		double sum = term;
		for (int n = 1; n < MAX_ITERATIONS; n++) {
			term *= x / (a + n);
			sum += term;
			if (Math.abs(term) < Math.abs(sum) * EPSILON) {
				break;
			}
		}
		return sum * Math.exp(-x + a * Math.log(x) - logGamma(a));
	}

	/** Lentz's method. */
	private static double upperContinuedFraction(double a, double x) {
		double b = x + 1 - a;
		double c = 1 / TINY;
		double d = 1 / b;
		double h = d;
		for (int i = 1; i < MAX_ITERATIONS; i++) {
			double an = -i * (i - a);
			b += 2;
			d = an * d + b;
			if (Math.abs(d) < TINY) {
				d = TINY;
			}
			c = b + an / c;
			if (Math.abs(c) < TINY) {
				c = TINY;
			}
			d = 1 / d;
			double delta = d * c;
			h *= delta;
			if (Math.abs(delta - 1) < EPSILON) {
				break;
			}
		}
		return Math.exp(-x + a * Math.log(x) - logGamma(a)) * h;
	}

	/** log Gamma(x) for x > 0 (Lanczos, g = 7). */
	static double logGamma(double x) {
		if (x < 0.5) {
			// Reflection.
			return Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - logGamma(1 - x);
		}
		double z = x - 1;
		double sum = LANCZOS[0];
		for (int i = 1; i < LANCZOS.length; i++) {
			sum += LANCZOS[i] / (z + i);
		}
		double t = z + 7.5;
		return 0.5 * Math.log(2 * Math.PI) + (z + 0.5) * Math.log(t) - t + Math.log(sum);
	}

}

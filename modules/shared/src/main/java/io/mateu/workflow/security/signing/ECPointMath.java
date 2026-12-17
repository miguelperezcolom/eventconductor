package io.mateu.workflow.security.signing;

import java.math.BigInteger;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECPoint;

/** The public point d·G of an EC private key, for keys given as PKCS#8 without their public part. */
final class ECPointMath {

    private ECPointMath() {
    }

    static ECPoint publicPoint(ECPrivateKey key) {
        var params = key.getParams();
        var p = ((ECFieldFp) params.getCurve().getField()).getP();
        var a = params.getCurve().getA();
        ECPoint result = ECPoint.POINT_INFINITY;
        ECPoint addend = params.getGenerator();
        var d = key.getS();
        for (int i = 0; i < d.bitLength(); i++) {
            if (d.testBit(i)) result = add(result, addend, p, a);
            addend = add(addend, addend, p, a);
        }
        return result;
    }

    private static ECPoint add(ECPoint P, ECPoint Q, BigInteger p, BigInteger a) {
        if (P.equals(ECPoint.POINT_INFINITY)) return Q;
        if (Q.equals(ECPoint.POINT_INFINITY)) return P;
        BigInteger lambda;
        if (P.getAffineX().equals(Q.getAffineX())) {
            if (!P.getAffineY().equals(Q.getAffineY()) || P.getAffineY().signum() == 0) return ECPoint.POINT_INFINITY;
            var num = P.getAffineX().pow(2).multiply(BigInteger.valueOf(3)).add(a);
            lambda = num.multiply(P.getAffineY().shiftLeft(1).modInverse(p)).mod(p);
        } else {
            lambda = Q.getAffineY().subtract(P.getAffineY())
                    .multiply(Q.getAffineX().subtract(P.getAffineX()).modInverse(p)).mod(p);
        }
        var x = lambda.pow(2).subtract(P.getAffineX()).subtract(Q.getAffineX()).mod(p);
        var y = lambda.multiply(P.getAffineX().subtract(x)).subtract(P.getAffineY()).mod(p);
        return new ECPoint(x, y);
    }
}

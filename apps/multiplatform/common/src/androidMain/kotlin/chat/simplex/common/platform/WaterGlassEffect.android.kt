    internal const val LIQUID_CAPSULE_ULTRA_AGSL = """
      uniform shader content;
      uniform float4 uGeom;   // (widthPx, heightPx, cornerRadiusPx, isDark)
      uniform float4 uFluid;  // (flowPhase, inertia, velocity, energy)
      uniform float2 uTilt;   // (tiltX, tiltY)
      uniform float4 uFrozen; // (frost, crackIntensity, crackSeed, 0)

      float2 hash22(float2 p) {
        float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
        p3 += dot(p3, p3.yzx + 33.33);
        return fract((p3.xx + p3.yz) * p3.zy);
      }

      float sdRoundedBox(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0))) - r;
      }

      // Плавный C2-профиль оптической фаски: нулевой стык с центром (без ступеньки) и чистая линза на кромке
      float profileFromDist(float d, float invBevel) {
        float t = clamp(-d * invBevel, 0.0, 1.0);
        float u = 1.0 - t;
        float u2 = u * u;
        return 1.0 - u2 * mix(sqrt(max(u, 0.0001)), u, 0.58);
      }

      float4 evalFrozenLiquidCrystal(float2 coord, float2 flowDir, float fluidHeight) {
        float2 warped = coord * 0.048 + flowDir * 5.6 + float2(fluidHeight * 0.90, -fluidHeight * 0.70);
        float4 s1 = sin(float4(
          warped.x * 1.15 + cos(warped.y * 1.25),
          warped.x * 0.58 + warped.y * 1.00 - sin(warped.x * 0.92 - warped.y * 0.54),
          -warped.x * 0.58 + warped.y * 1.00 + cos(warped.x * 0.88 + warped.y * 0.62),
          (warped.x - warped.y) * 0.82
        ));
        float r1 = 1.0 - abs(s1.x);
        float r2 = 1.0 - abs(s1.y);
        float r3 = 1.0 - abs(s1.z);
        float mainVein = max(r1 * r1, max(r2 * r2, r3 * r3));

        float2 fine = coord * 0.145 + float2(s1.y, s1.z) * 1.45 + flowDir * 3.6;
        float4 s2 = sin(float4(
          fine.x * 1.10 + fine.y * 0.62,
          fine.x * 0.54 - fine.y * 1.22 + 1.5707963,
          fine.x * 0.90 - fine.y * 0.88 + s1.w,
          fine.x * 1.42 + fine.y * 1.18
        ));
        float f1 = abs(s2.x);
        float f2 = abs(s2.y);
        float f3 = abs(s2.z);
        float facetSharp = 1.0 - min(min(f1, f2), f3);
        float ridge = clamp(mainVein * 0.56 + facetSharp * facetSharp * 0.62, 0.0, 1.0);
        float density = clamp(mainVein * 0.48 + facetSharp * 0.44, 0.0, 1.0);

        float2 facetGrad = float2(
          (s1.x - s1.y) * 0.58 + (f1 - f2) * 0.92,
          (s1.z - s1.x) * 0.58 + (f3 - f1) * 0.92
        );
        return float4(density, facetGrad.x, facetGrad.y, ridge);
      }

      float evalUltra(
        float profile,
        float uvX, float uvY,
        float cosX1, float cosX2,
        float sinY1, float sinY2,
        float w3x, float cosW3y,
        float normX, float normY, float sloshWave,
        float warpAmp, float oct3Amp, float swellAmp,
        float sloshYSlope, float tiltXSlope,
        float p34, float p28, float2 pW2
      ) {
        float w1x = uvX + (sinY1 + cosX1) * warpAmp;
        float w1y = uvY + (cosX2 + sinY2) * warpAmp;
        float w2x = w1x * 2.25 + pW2.x;
        float w2y = w1y * 2.25 + pW2.y;

        float4 waves = sin(float4(
          w1x * 1.38 + w1y * 0.82 + p34,
          w1x * 0.90 - w1y * 1.54 - p28 + 1.5707963,
          w2x * 1.20 - w2y * 0.95,
          w2x * 0.80 + w2y * 1.40 + 1.5707963
        ));
        float oct1 = waves.x * 0.56 + waves.y * 0.44;
        float oct2 = (waves.z + waves.w) * 0.30;
        float oct3 = sin(w3x + cosW3y) * oct3Amp;

        float sloshTilt = sloshYSlope * normY + tiltXSlope * normX;
        float liquidSwell = (oct1 * 0.65 + oct2 * 0.32 + oct3) * swellAmp;

        float waveWeight = 0.26 + 0.42 * (1.0 - profile);
        return profile * (1.42 + sloshTilt * 0.36) + liquidSwell * waveWeight + sloshWave * (0.35 + 0.65 * profile);
      }

      half3 thinFilmIridescence(float cosTheta, float phase) {
        float opd = 3.2 * cosTheta + phase * 0.42;
        float3 irid = 0.5 + 0.5 * cos(6.28318 * (opd + float3(0.0, 0.33, 0.67)));
        return half3(irid);
      }

      half4 main(float2 fragCoord) {
        float2 resolution = uGeom.xy;
        float cornerRadius = uGeom.z;
        float isDark = uGeom.w;

        float flowPhase = uFluid.x;
        float inertia = uFluid.y;
        float velocity = uFluid.z;
        float energy = uFluid.w;
        float2 tilt = uTilt;
        float frost = uFrozen.x;
        float crack = uFrozen.y;
        float crackSeed = uFrozen.z;
        bool isFrozen = frost > 0.001;

        float3 l1 = normalize(float3(-0.36 + tilt.x * 0.92, -0.68 + inertia * 0.28 + tilt.y * 0.78, 0.78));
        float3 halfVec1 = normalize(l1 + float3(0.0, 0.0, 1.0));
        float3 l2 = normalize(float3(0.48 - tilt.x * 0.78, 0.70 - inertia * 0.24 - tilt.y * 0.66, 0.64));
        float3 halfVec2 = normalize(l2 + float3(0.0, 0.0, 1.0));

        float2 halfSize = max(resolution * 0.5, float2(1.0));
        float minHalf = min(halfSize.x, halfSize.y);
        float r = min(cornerRadius, minHalf);
        float2 p = fragCoord - halfSize;
        float d = sdRoundedBox(p, halfSize, r);

        float bevel = clamp(min(minHalf * 0.32, r * 0.42 + 3.5), 4.5, 22.0);
        float invBevel = 1.0 / max(bevel, 1.0);
        float stepPx = clamp(bevel * 0.09, 0.85, 1.45);

        float profC, profL, profR, profU, profD;
        if (-d > bevel + stepPx) {
          profC = 1.0; profL = 1.0; profR = 1.0; profU = 1.0; profD = 1.0;
        } else {
          profC = profileFromDist(d, invBevel);
          profL = profileFromDist(sdRoundedBox(p - float2(stepPx, 0.0), halfSize, r), invBevel);
          profR = profileFromDist(sdRoundedBox(p + float2(stepPx, 0.0), halfSize, r), invBevel);
          profU = profileFromDist(sdRoundedBox(p - float2(0.0, stepPx), halfSize, r), invBevel);
          profD = profileFromDist(sdRoundedBox(p + float2(0.0, stepPx), halfSize, r), invBevel);
        }

        float fluidTiltMult = isFrozen ? 0.0 : 1.0;
        float p45 = flowPhase * 0.45;
        float p32 = flowPhase * 0.32;
        float p38 = flowPhase * 0.38;
        float p28 = flowPhase * 0.28;
        float p34 = flowPhase * 0.34;
        float p52 = flowPhase * 0.52;
        float2 pW2 = float2(flowPhase * 0.55, -flowPhase * 0.46);
        float pW3x = flowPhase * 0.85;
        float pW3y = -flowPhase * 0.72;

        float invYScale = 0.018 / (1.0 + energy * 0.28);
        // Более выраженный скульптурный рельеф застывшего льда для живых преломлений
        float warpAmp = (isFrozen ? (0.78 + frost * 0.28) : (0.46 + energy * 0.38));
        float oct3Amp = (isFrozen ? (0.16 + frost * 0.14) : (0.05 + energy * 0.14));
        float swellAmp = (isFrozen ? (0.82 + frost * 0.52) : (0.30 + energy * 0.85));
        float invHalfX = 1.0 / max(halfSize.x, 1.0);
        float invHalfY = 1.0 / max(halfSize.y, 1.0);
        float sloshYSlope = inertia * 1.05 + velocity * 0.18 + tilt.y * 0.40 * fluidTiltMult;
        float tiltXSlope = tilt.x * 0.40 * fluidTiltMult;
        float waveAmp = energy * 0.48;
        float inertiaWave = inertia * 2.2;
        float tiltXOff = tilt.x * 1.05 * fluidTiltMult;
        float tiltYOff = tilt.y * 0.90 * fluidTiltMult - p52;

        float xC = fragCoord.x;
        float xL = xC - stepPx;
        float xR = xC + stepPx;

        float3 uvX3 = float3(xC, xL, xR) * 0.018 + tiltXOff;
        float3 cosX1 = cos(uvX3 * 1.25 - p32);
        float3 cosX2 = cos(uvX3 * 1.45 - p38);

        float3 w3x3 = float3(xC, xL, xR) * 0.055 + pW3x;
        float normXC = p.x * invHalfX;
        float normXL = (p.x - stepPx) * invHalfX;
        float normXR = (p.x + stepPx) * invHalfX;

        float yC = fragCoord.y;
        float yU = yC - stepPx;
        float yD = yC + stepPx;

        float3 uvY3 = float3(yC, yU, yD) * invYScale + tiltYOff;
        float3 sinY1 = sin(uvY3 * 1.55 + p45);
        float3 sinY2 = sin(uvY3 * 1.18 + p28);
        float3 cosW3y3 = cos((float3(yC, yU, yD) * 0.055 + pW3y) * 1.15);

        float3 normY3 = float3(p.y, p.y - stepPx, p.y + stepPx) * invHalfY;
        float3 sw3 = sin(normY3 * 2.9 - inertiaWave) * waveAmp;

        float hC = evalUltra(profC, uvX3.x, uvY3.x, cosX1.x, cosX2.x, sinY1.x, sinY2.x, w3x3.x, cosW3y3.x, normXC, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hL = evalUltra(profL, uvX3.y, uvY3.x, cosX1.y, cosX2.y, sinY1.x, sinY2.x, w3x3.y, cosW3y3.x, normXL, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hR = evalUltra(profR, uvX3.z, uvY3.x, cosX1.z, cosX2.z, sinY1.x, sinY2.x, w3x3.z, cosW3y3.x, normXR, normY3.x, sw3.x, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hU = evalUltra(profU, uvX3.x, uvY3.y, cosX1.x, cosX2.x, sinY1.y, sinY2.y, w3x3.x, cosW3y3.y, normXC, normY3.y, sw3.y, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);
        float hD = evalUltra(profD, uvX3.x, uvY3.z, cosX1.x, cosX2.x, sinY1.z, sinY2.z, w3x3.x, cosW3y3.z, normXC, normY3.z, sw3.z, warpAmp, oct3Amp, swellAmp, sloshYSlope, tiltXSlope, p34, p28, pW2);

        float edgeMask = 1.0 - smoothstep(-bevel * 1.12, -bevel * 0.08, d);
        float edgeRim = 1.0 - edgeMask;

        float2 inner3D = float2(normXC, normY3.x) * (0.065 * (0.30 + 0.70 * edgeMask));
        float innerDomeZ = max(0.0, 1.0 - 0.32 * (normXC * normXC + normY3.x * normY3.x));

        float2 fluidGrad = float2(hR - hL, hD - hU) / (2.0 * stepPx);
        float2 grad = fluidGrad;

        float frozenRidge = 0.0;
        float frozenDeep = 0.0;
        float frozenEdgeCrust = 0.0;
        float frozenRimProx = 0.0;
        float2 frozenFacetGrad = float2(0.0);

        float crackLine = 0.0;
        float crackHalo = 0.0;
        float2 crackNormal = float2(0.0);
        float2 shardMicroTilt = float2(0.0);

        if (isFrozen) {
          float4 fTop = evalFrozenLiquidCrystal(fragCoord, fluidGrad, hC);
          float2 deepParallax = tilt * 18.0 + float2(normXC, normY3.x) * 11.0;
          float4 fDeep = evalFrozenLiquidCrystal(fragCoord * 0.86 + deepParallax, fluidGrad * 0.85, hC);

          // Ледяная корка и иней жмутся к внешним краям и углам — центр остаётся прозрачным преломляющим льдом
          float2 qCorner = abs(p) - halfSize + r;
          float rimProximity = clamp(1.0 + d / mix(bevel * 0.80, bevel * 1.70, frost), 0.0, 1.0);
          float edgeIceMask = rimProximity * rimProximity;
          float cornerStress = (qCorner.x > 0.0 && qCorner.y > 0.0) ? (0.30 * rimProximity) : 0.0;
          frozenRimProx = rimProximity;

          frozenRidge = smoothstep(0.46 - frost * 0.14, 0.92, fTop.w * (0.20 + 0.80 * rimProximity + cornerStress) + abs(hC - 1.42) * 0.10)
                      * (0.14 + 0.86 * rimProximity);
          frozenDeep = smoothstep(0.54 - frost * 0.12, 0.94, fDeep.x * (0.10 + 0.90 * edgeIceMask)) * rimProximity;
          frozenEdgeCrust = smoothstep(0.60 - frost * 0.24, 0.95, edgeIceMask + fTop.x * 0.34 + cornerStress)
                          * smoothstep(0.0, 0.16, rimProximity);

          // Сильное оптическое преломление на гранях застывшей жидкости (максимум по периметру + живые волны в теле)
          frozenFacetGrad = fTop.yz * (0.88 * (0.22 + 0.78 * rimProximity)) + fDeep.yz * (0.38 * frozenDeep);
          grad += frozenFacetGrad * (0.098 * (0.45 + 0.55 * frost));

          if (crack > 0.001) {
            float2 sHash1 = hash22(float2(crackSeed * 3.17, 1.73));
            float2 sHash2 = hash22(float2(crackSeed * 5.41, 4.19));
            float2 imp1 = (sHash1 * 1.4 - 0.7);
            float2 imp2 = (sHash2 * 1.4 - 0.7);
            float distImp = min(length(float2(normXC, normY3.x) - imp1), length(float2(normXC, normY3.x) - imp2));
            float crackReach = smoothstep(1.32 - crack * 1.28, 0.10, distImp - rimProximity * 0.25);

            if (crackReach > 0.005) {
              float2 cPos = fragCoord * 0.0155 + fluidGrad * 1.35 + float2(fTop.y, fTop.z) * 0.14;
              float2 nCell = floor(cPos);
              float2 fCell = fract(cPos);
              float2 seedVec = float2(crackSeed * 1.9, crackSeed * 3.1);

              float d1 = 8.0;
              float d2 = 8.0;
              float2 r1 = float2(0.0);
              float2 r2 = float2(0.0);
              float2 bestCell = nCell;

              for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                  float2 g = float2(float(i), float(j));
                  float2 cid = nCell + g;
                  float2 o = hash22(cid + seedVec);
                  float2 rv = g + (0.14 + 0.72 * o) - fCell;
                  float dd = dot(rv, rv);
                  if (dd < d1) {
                    d2 = d1; r2 = r1;
                    d1 = dd; r1 = rv;
                    bestCell = cid;
                  } else if (dd < d2) {
                    d2 = dd; r2 = rv;
                  }
                }
              }

              float2 diffR = r2 - r1;
              float diffLen = max(length(diffR), 0.0001);
              float2 edgeDir = diffR / diffLen;
              float edgeDist = dot(0.5 * (r1 + r2), edgeDir);

              float2 shardRnd = hash22(bestCell + float2(11.3, 7.1));
              float shardPresence = smoothstep(1.05 - crack * 1.05, 0.05, shardRnd.x * 0.65 + (1.0 - crackReach) * 0.65);

              float crackWidth = 0.024 + crack * 0.018;
              float sharpLine = (1.0 - smoothstep(0.0, crackWidth, edgeDist)) * crackReach * shardPresence;
              float wallGlow = (1.0 - smoothstep(0.0, crackWidth * 4.2, edgeDist)) * crackReach * shardPresence;

              float subCrack = 0.0;
              if (crack > 0.45) {
                float2 subP = (fragCoord + tilt * 10.0) * 0.032 + float2(fDeep.y, fDeep.z) * 0.25;
                float2 sn = floor(subP);
                float2 sf = fract(subP);
                float sd1 = 8.0;
                float sd2 = 8.0;
                for (int sj = -1; sj <= 1; sj++) {
                  for (int si = -1; si <= 1; si++) {
                    float2 sg = float2(float(si), float(sj));
                    float2 so = hash22(sn + sg + seedVec * 1.7);
                    float2 srv = sg + (0.15 + 0.70 * so) - sf;
                    float sdd = dot(srv, srv);
                    if (sdd < sd1) { sd2 = sd1; sd1 = sdd; }
                    else if (sdd < sd2) { sd2 = sdd; }
                  }
                }
                float sEdge = sqrt(sd2) - sqrt(sd1);
                subCrack = (1.0 - smoothstep(0.0, 0.042, sEdge)) * smoothstep(0.45, 0.95, crack) * crackReach * 0.65;
              }

              crackLine = clamp(sharpLine + subCrack * 0.75, 0.0, 1.0);
              crackHalo = clamp(wallGlow + subCrack * 0.55, 0.0, 1.0);
              crackNormal = edgeDir;
              shardMicroTilt = (shardRnd - 0.5) * (0.28 * crack * crackReach);
            }
          }
        }

        float normalGain = isFrozen ? 26.5 : 22.0;
        float2 nXY = float2(-grad.x * normalGain + inner3D.x, -grad.y * normalGain + inner3D.y);
        if (isFrozen) {
          nXY += shardMicroTilt + crackNormal * (crackLine * 1.95 + crackHalo * 0.48);
        }
        float3 N = normalize(float3(nXY.x, nXY.y, 1.0));

        float cosT = sqrt(max(1.0 - 0.42165626 * max(1.0 - N.z * N.z, 0.0), 0.0001));
        float snellK = 0.64935065 * N.z - cosT;
        float2 Txy = snellK * N.xy;
        float negTz = 0.64935065 - snellK * N.z;

        // В Frozen Ultra усиливаем толщину оптического преломления (особенно на кромке и волнах льда)
        float slabDepth = (isFrozen ? bevel * (0.88 + 1.92 * edgeRim) : bevel * (0.62 + 1.38 * edgeRim))
          + (isFrozen ? 6.5 : 4.5) * innerDomeZ
          + (isFrozen ? 11.0 : 7.5) * clamp(hC * 0.45, 0.0, 1.0)
          + energy * (bevel * 0.58);
        float2 refractShift = (Txy / max(negTz, 0.28)) * slabDepth + tilt * (bevel * 0.24 * edgeRim + 2.4 * innerDomeZ + 1.0);

        if (isFrozen) {
          refractShift += frozenFacetGrad * (17.5 * (0.45 + 0.55 * frost) * (0.28 + 0.72 * frozenRimProx));
          if (crackHalo > 0.001) {
            refractShift += crackNormal * ((crackLine * 17.5 + crackHalo * 5.2) * (0.55 + 0.45 * crack));
          }
        }

        float slope = length(N.xy);
        float2 dispDir = N.xy / max(slope, 0.001);
        float clampedSlope = clamp(slope, 0.0, 1.0);
        float prismStrength = sqrt(clampedSlope * sqrt(max(clampedSlope, 0.0001)));
        float rimDispMask = 0.03 + 0.97 * edgeRim * edgeRim;
        float dispPx = prismStrength * (bevel * 0.16 + energy * bevel * 0.11) * rimDispMask;
        if (isFrozen) {
          dispPx += (frozenRidge * 4.2 + frozenDeep * 1.5) * (0.45 + 0.55 * frost) * (0.24 + 0.76 * frozenRimProx);
          dispPx += crackLine * 7.5 + crackHalo * 2.2;
        }

        float2 maxCoord = max(resolution - float2(1.0), float2(0.0));
        float2 baseCoord = fragCoord + refractShift;

        half3 s0, s2, s3, s4, s6, spectral;
        if (dispPx < 0.22) {
          s3 = content.eval(clamp(baseCoord, float2(0.0), maxCoord)).rgb;
          s0 = s3; s2 = s3; s4 = s3; s6 = s3;
          spectral = s3;
        } else if (dispPx < 1.15) {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,            float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis, float2(0.0), maxCoord)).rgb;
          s2 = mix(s3, s0, half(0.35));
          s4 = mix(s3, s6, half(0.35));
          spectral = half3(
            s0.r * half(0.70) + s3.r * half(0.30),
            s0.g * half(0.18) + s3.g * half(0.64) + s6.g * half(0.18),
            s3.b * half(0.30) + s6.b * half(0.70)
          );
        } else {
          float2 dispAxis = dispDir * dispPx;
          s0 = content.eval(clamp(baseCoord + dispAxis,        float2(0.0), maxCoord)).rgb;
          half3 s1 = content.eval(clamp(baseCoord + dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s2 = content.eval(clamp(baseCoord + dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          s3 = content.eval(clamp(baseCoord,                   float2(0.0), maxCoord)).rgb;
          s4 = content.eval(clamp(baseCoord - dispAxis * 0.33, float2(0.0), maxCoord)).rgb;
          half3 s5 = content.eval(clamp(baseCoord - dispAxis * 0.66, float2(0.0), maxCoord)).rgb;
          s6 = content.eval(clamp(baseCoord - dispAxis,        float2(0.0), maxCoord)).rgb;

          spectral =
            s0 * half3(0.38, 0.00, 0.00) +
            s1 * half3(0.32, 0.14, 0.00) +
            s2 * half3(0.20, 0.26, 0.00) +
            s3 * half3(0.10, 0.34, 0.08) +
            s4 * half3(0.00, 0.20, 0.26) +
            s5 * half3(0.00, 0.06, 0.38) +
            s6 * half3(0.00, 0.00, 0.28);
        }

        half3 f1 = s3;
        half3 f2 = s3;
        half3 refracted = spectral;
        if (edgeMask > 0.001) {
          float2 tang = float2(-dispDir.y, dispDir.x);
          // В Frozen оставляем центр кристально резким, чтобы преломления фона читались чётко
          float2 frostVec = tang * ((isFrozen ? (0.75 + energy * 0.8) : (1.8 + energy * 1.4)) * edgeMask);
          f1 = content.eval(clamp(baseCoord + frostVec, float2(0.0), maxCoord)).rgb;
          f2 = content.eval(clamp(baseCoord - frostVec, float2(0.0), maxCoord)).rgb;
          half3 frostedCenter = spectral * half(0.64) + (f1 + f2) * half(0.18);
          refracted = mix(spectral, frostedCenter, half(edgeMask * (isFrozen ? 0.12 : 0.36)));
        }

        half luma = dot(refracted, half3(0.299, 0.587, 0.114));
        refracted = clamp(mix(half3(luma), refracted, half(isFrozen ? 1.14 : 1.10)), half3(0.0), half3(1.0));

        half3 bloomAvg = (s0 + s2 + s4 + s6 + f1 + f2) * half(0.1666);
        half bloomLuma = dot(bloomAvg, half3(0.299, 0.587, 0.114));
        half bloomMask = smoothstep(half(0.58), half(0.96), bloomLuma);

        float Ry = 2.0 * N.z * N.y;
        float ndotv = clamp(N.z, 0.0, 1.0);
        float omvF = max(1.0 - ndotv, 0.0001);
        float omv2 = omvF * omvF;
        half fresnel = half(0.04 + 0.96 * mix(omv2 * sqrt(omvF), omv2 * omvF, 0.65));

        half envPitch = half(clamp(-Ry * 0.55 + 0.5 + tilt.y * 0.48, 0.0, 1.0));
        half envHorizon = half(exp2(-abs(Ry + tilt.y * 0.55) * 7.213475));
        half3 skyCol = isFrozen
          ? mix(half3(0.26, 0.54, 0.84), half3(0.96, 0.99, 1.0), envPitch)
          : mix(half3(0.32, 0.52, 0.76), half3(1.0, 0.99, 0.97), envPitch);
        half3 envColor = skyCol + half3(0.94, 0.99, 1.0) * (envHorizon * half(isFrozen ? 0.42 : 0.34));

        half h1 = half(max(0.0, dot(N, halfVec1)));
        half h1_2 = h1 * h1;
        half h1_4 = h1_2 * h1_2;
        half h1_8 = h1_4 * h1_4;
        half h1_16 = h1_8 * h1_8;
        half specPinpoint = (h1_16 * h1_16) * h1_16 * h1_4 * h1_2;
        half specMid = h1_8 * h1_2 * h1;

        half h2 = half(max(0.0, dot(N, halfVec2)));
        half h2_2 = h2 * h2;
        half h2_4 = h2_2 * h2_2;
        half h2_8 = h2_4 * h2_4;
        half specBack = (h2_8 * h2_8) * h2_4;

        float laplacian = hL + hR + hU + hD - 4.0 * hC;
        float cw1 = sin(fragCoord.x * 0.030 + flowPhase * 1.1 + N.x * 5.2 + tilt.x * 3.0);
        float cw2 = cos(fragCoord.y * 0.026 - flowPhase * 0.85 + N.y * 5.2 + tilt.y * 2.6);
        half cn = half(max(0.0, 0.5 + 0.5 * cw1 * cw2));
        half cn2 = cn * cn;
        half causticNet = cn2 * cn * mix(half(1.0), cn, half(0.2));
        half caustic = half(clamp(-laplacian * 3.2 + float(causticNet) * 0.34, 0.0, 1.0) * (0.40 + energy * 0.75) * (0.28 + 0.72 * edgeRim));

        float outerEdgeW = max(1.6, bevel * 0.11);
        float innerGlowW = max(4.0, bevel * 0.48);
        half innerRimGlow = half(smoothstep(-innerGlowW, -outerEdgeW * 0.7, d) * (1.0 - smoothstep(-outerEdgeW * 0.7, 0.5, d)));
        half outerSpecularEdge = half(smoothstep(-outerEdgeW, -0.35, d) * (1.0 - smoothstep(-0.35, 0.55, d)));
        half3 irid = thinFilmIridescence(ndotv, flowPhase * 0.7 + tilt.x * 2.6 + tilt.y * 1.8 + (p.x - p.y) * 0.0045);

        half darkH = half(isDark);
        half reflScale = mix(half(0.24), half(0.18), darkH);
        half specScale = mix(half(0.46), half(0.40), darkH);
        half causticScale = mix(half(0.11), half(0.085), darkH);
        half iridScale = mix(half(0.048), half(0.040), darkH);

        half3 color = refracted;
        color += bloomAvg * (bloomMask * mix(half(0.11), half(0.085), darkH));
        color = mix(color, envColor, fresnel * reflScale);
        color += irid * ((fresnel * half(0.45) * half(edgeRim) + innerRimGlow * half(0.75)) * iridScale);
        color += half3(1.0, 0.99, 0.97) * (specPinpoint * specScale + specMid * half(0.068));
        color += half3(0.78, 0.92, 1.0) * (specBack * specScale * half(0.52) + caustic * causticScale);
        color += mix(half3(1.0), irid, half(0.14)) * (outerSpecularEdge * mix(half(0.28), half(0.22), darkH));

        if (isFrozen) {
          half fLvl = half(frost);
          half fRidge = half(frozenRidge);
          half fDeep = half(frozenDeep);
          half fCrust = half(frozenEdgeCrust);
          half fRim = half(frozenRimProx);
          half fRim2 = fRim * fRim;

          // Лёгкое матовое рассеивание строго на самой внешней ледяной корке (0 доп. сэмплов)
          color = mix(color, bloomAvg, fCrust * fLvl * half(0.32));

          // Прозрачный центр с чистым преломлением, холодный иней — по периметру и углам
          half3 glacialTint = mix(half3(0.86, 0.95, 1.0), half3(0.56, 0.80, 0.98), darkH);
          half3 deepGlacial = mix(half3(0.76, 0.91, 1.0), half3(0.36, 0.64, 0.88), darkH);
          color = mix(color, deepGlacial, fLvl * mix(half(0.015), half(0.025), darkH) + fDeep * mix(half(0.09), half(0.12), darkH));
          color = mix(color, glacialTint, fCrust * fLvl * mix(half(0.28), half(0.24), darkH));

          float tiltMag = clamp(length(tilt), 0.0, 1.35);
          float sweepPos = normXC * tilt.x + normY3.x * tilt.y;
          half tiltWave = half(exp2(-abs(sweepPos - 0.12) * 3.4) * (0.28 + 0.92 * clamp(tiltMag * 1.15, 0.0, 1.0)));

          float3 crystalN = normalize(float3(
            N.x + frozenFacetGrad.x * 1.95,
            N.y + frozenFacetGrad.y * 1.95,
            max(N.z, 0.22)
          ));
          half ch1 = half(max(0.0, dot(crystalN, halfVec1)));
          half ch2 = ch1 * ch1;
          half ch4 = ch2 * ch2;
          half ch8 = ch4 * ch4;
          half ch16 = ch8 * ch8;

          half cb1 = half(max(0.0, dot(crystalN, halfVec2)));
          half cb4 = (cb1 * cb1) * (cb1 * cb1);
          half cb8 = cb4 * cb4;

          half3 opalBloom = mix(half3(0.84, 0.96, 1.0), irid * half(0.62) + half3(0.48, 0.54, 0.60), half(0.38));
          half ridgeSpec = (ch16 * half(1.05) + cb8 * half(0.52)) * (half(0.58) + half(tiltMag) * half(0.85));
          half broadBloom = (ch4 * half(0.24) + tiltWave * half(0.55) + bloomMask * half(0.18))
            * (fRidge * half(0.65) + fDeep * half(0.32) + fCrust * half(0.58))
            * (half(0.14) + half(0.86) * fRim2);

          // Хрустальный отблеск на гранях льда без молочной пелены
          color += half3(0.96, 0.995, 1.0) * (fRidge * (half(0.03) + ridgeSpec * half(0.88)));
          color += (opalBloom + bloomAvg * half(0.26)) * (broadBloom * fLvl * mix(half(0.46), half(0.42), darkH));

          if (crackHalo > 0.001) {
            half cLine = half(crackLine);
            half cHalo = half(crackHalo);
            float3 crackWallN = normalize(float3(crackNormal.x * 0.86, crackNormal.y * 0.86, 0.51));
            half wDot1 = half(abs(dot(crackWallN, halfVec1)));
            half wDot2 = half(abs(dot(crackWallN, halfVec2)));
            half wallCatch = (wDot1 * wDot1 * wDot1 * wDot1) + (wDot2 * wDot2 * wDot2) * half(0.65);
            half tiltFlare = half(0.62) + half(tiltMag) * half(0.95) + tiltWave * half(0.70);

            color *= half(1.0) - cLine * half(0.26);
            half3 crackEdgeCol = mix(half3(0.96, 0.995, 1.0), irid * half(0.55) + half3(0.65, 0.72, 0.80), half(0.38));
            color += crackEdgeCol * (cLine * (half(0.46) + wallCatch * half(0.90) * tiltFlare));
            color += (opalBloom + half3(0.78, 0.94, 1.0) * half(0.35))
              * (cHalo * (half(0.14) + wallCatch * half(0.52)) * tiltFlare);
          }
        }

        return half4(clamp(color, half3(0.0), half3(1.0)), half(1.0));
      }
    """

//
//  Copyright (c) 2015 Paperspace Co. All rights reserved.
//
//  Permission is hereby granted, free of charge, to any person obtaining a copy
//  of this software and associated documentation files (the "Software"), to
//  deal in the Software without restriction, including without limitation the
//  rights to use, copy, modify, merge, publish, distribute, sublicense, and/or
//  sell copies of the Software, and to permit persons to whom the Software is
//  furnished to do so, subject to the following conditions:
//
//  The above copyright notice and this permission notice shall be included in
//  all copies or substantial portions of the Software.
//
//  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
//  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
//  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
//  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
//  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
//  FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS
//  IN THE SOFTWARE.
//


// universal module definition
(function (root, factory) {
    if (typeof define === 'function' && define.amd) {
        // AMD. Register as an anonymous module.
        define([], factory);
    } else if (typeof exports === 'object') {
        // Node. Does not work with strict CommonJS, but
        // only CommonJS-like environments that support module.exports,
        // like Node.
        module.exports = factory();
    } else {
        // Browser globals (root is window)
        root.YUVCanvas = factory();
    }
}(this, function () {


/**
 * This class can be used to render output pictures from an H264bsdDecoder to a canvas element.
 * If available the content is rendered using WebGL.
 */
  function YUVCanvas(parOptions) {

    parOptions = parOptions || {};

    this.canvasElement = parOptions.canvas || document.createElement("canvas");
    this.contextOptions = parOptions.contextOptions;

    this.type = parOptions.type || "yuv420";

    this.customYUV444 = parOptions.customYUV444;

    this.conversionType = parOptions.conversionType || "rec601";

    this.width = parOptions.width || 640;
    this.height = parOptions.height || 320;

    this.animationTime = parOptions.animationTime || 0;

    this.reusePlaneTextures = parOptions.reusePlaneTextures === true;

    this.canvasElement.width = this.width;
    this.canvasElement.height = this.height;

    this.initContextGL();

    if(this.contextGL) {
      this.initProgram();
      this.initBuffers();
      this.initTextures();
    };

    if (this.type === "yuv420") {
      this.drawNextOuptutPictureGL = this.drawPlanarPicture;
    } else if (this.type === "yuv422") {
      this.drawNextOuptutPictureGL = this.drawPackedPicture;
    }
  }

  YUVCanvas.prototype.drawPlanarPicture = function(par) {
    var gl = this.contextGL;
    var width = this.width;
    var height = this.height;
    var chromaWidth = this.customYUV444 ? width : width / 2;
    var chromaHeight = this.customYUV444 ? height : height / 2;
    var yDataPerRow = par.yDataPerRow || width;
    var yRowCnt = par.yRowCnt || height;
    // Legacy uploads default to half-size strides even in custom 444 mode.
    var uDataPerRow = par.uDataPerRow || (this.reusePlaneTextures ? chromaWidth : width / 2);
    var uRowCnt = par.uRowCnt || (this.reusePlaneTextures ? chromaHeight : height / 2);
    var vDataPerRow = par.vDataPerRow || uDataPerRow;
    var vRowCnt = par.vRowCnt || uRowCnt;

    gl.viewport(0, 0, width, height);
    this.uploadTextureCoordinates(this.texturePosBuffer, this.yCoords,
        width / yDataPerRow, height / yRowCnt);
    this.uploadTextureCoordinates(this.uTexturePosBuffer, this.uCoords,
        chromaWidth / uDataPerRow, chromaHeight / uRowCnt);
    this.uploadTextureCoordinates(this.vTexturePosBuffer, this.vCoords,
        chromaWidth / vDataPerRow, chromaHeight / vRowCnt);

    // Attempt every plane even when another fails, so each cache can recover.
    var yReady = this.uploadFramePlane(gl.TEXTURE0, this.yTextureRef, this.yTextureSize,
        yDataPerRow, yRowCnt, par.yData);
    var uReady = this.uploadFramePlane(gl.TEXTURE1, this.uTextureRef, this.uTextureSize,
        uDataPerRow, uRowCnt, par.uData);
    var vReady = this.uploadFramePlane(gl.TEXTURE2, this.vTextureRef, this.vTextureSize,
        vDataPerRow, vRowCnt, par.vData);
    if (yReady && uReady && vReady) gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  };

  YUVCanvas.prototype.drawPackedPicture = function(par) {
    var gl = this.contextGL;
    var width = this.width;
    var height = this.height;
    var dataPerRow = par.dataPerRow || (width * 2);
    var rowCnt = par.rowCnt || height;

    gl.viewport(0, 0, width, height);
    this.uploadTextureCoordinates(this.texturePosBuffer, this.yCoords,
        width / (dataPerRow / 2), height / rowCnt);

    if (!this.reusePlaneTextures) {
      gl.uniform2f(gl.getUniformLocation(this.shaderProgram, 'resolution'), dataPerRow, height);
    } else if (this.lastResolutionWidth !== dataPerRow || this.lastResolutionHeight !== height) {
      gl.uniform2f(this.resolutionLocation, dataPerRow, height);
      this.lastResolutionWidth = dataPerRow;
      this.lastResolutionHeight = height;
    }

    if (this.uploadFramePlane(gl.TEXTURE0, this.textureRef, this.yTextureSize,
        dataPerRow, rowCnt, par.data)) gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  };

  YUVCanvas.prototype.uploadFramePlane = function(unit, texture, size, width, height, data) {
    var gl = this.contextGL;
    gl.activeTexture(unit);
    if (this.reusePlaneTextures) return this.uploadPlane(texture, size, width, height, data);
    gl.bindTexture(gl.TEXTURE_2D, texture);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.LUMINANCE, width, height, 0,
        gl.LUMINANCE, gl.UNSIGNED_BYTE, data);
    return true;
  };

  // Reuse the CPU-side coordinates in both upload modes. Keep bufferData each
  // frame to preserve buffer orphaning on hidden canvases.
  YUVCanvas.prototype.uploadTextureCoordinates = function(buffer, state, right, bottom) {
    var values = state.values;
    if (state.right !== right || state.bottom !== bottom) {
      values[0] = values[4] = right;
      values[5] = values[7] = bottom;
      state.right = right;
      state.bottom = bottom;
    }
    var gl = this.contextGL;
    gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
    gl.bufferData(gl.ARRAY_BUFFER, values, gl.DYNAMIC_DRAW);
  };

  // Uploads are checked for short data and exceptions, without a GPU-synchronizing getError().
  YUVCanvas.prototype.uploadPlane = function(texture, size, width, height, data) {
    // A short plane can fail silently with INVALID_OPERATION. Do not cache it.
    if (data == null || typeof data.byteLength !== 'number' ||
        !isFinite(width) || !isFinite(height) || width <= 0 || height <= 0 ||
        width !== Math.floor(width) || height !== Math.floor(height) ||
        data.byteLength < width * height) {
      size.width = size.height = 0;
      size.reuseFrames = 0;
      return false;
    }

    var gl = this.contextGL;
    try {
      gl.bindTexture(gl.TEXTURE_2D, texture);

      // Decoder strides can be non-multiples of four.
      if (width % 4 !== 0 && !this.unpackAlignmentOne) {
        gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
        this.unpackAlignmentOne = true;
      }

      // WebGL reports some allocation failures only via getError(), which
      // stalls the first frame. Periodically redefine the texture instead:
      // an undetected failed allocation gets another allocation attempt.
      if (size.width === width && size.height === height && size.reuseFrames < 29) {
        gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, width, height,
            gl.LUMINANCE, gl.UNSIGNED_BYTE, data);
        size.reuseFrames++;
      } else {
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.LUMINANCE, width, height, 0,
            gl.LUMINANCE, gl.UNSIGNED_BYTE, data);
        size.width = width;
        size.height = height;
        size.reuseFrames = 0;
      }
      return true;
    } catch (e) {
      // Retry allocation on a later valid frame if the driver throws.
      size.width = size.height = 0;
      size.reuseFrames = 0;
      if (e instanceof TypeError) throw e;
      return false;
    }
  };

  /**
 * Returns true if the canvas supports WebGL
 */
  YUVCanvas.prototype.isWebGL = function() {
    return this.contextGL;
  };

  /**
 * Create the GL context from the canvas element
 */
  YUVCanvas.prototype.initContextGL = function() {
    var canvas = this.canvasElement;
    var gl = null;

    var validContextNames = ["webgl", "experimental-webgl", "moz-webgl", "webkit-3d"];
    var nameIndex = 0;

    while(!gl && nameIndex < validContextNames.length) {
      var contextName = validContextNames[nameIndex];

      try {
        if (this.contextOptions){
          gl = canvas.getContext(contextName, this.contextOptions);
        }else{
          gl = canvas.getContext(contextName);
        };
      } catch (e) {
        gl = null;
      }

      if(!gl || typeof gl.getParameter !== "function") {
        gl = null;
      }

      ++nameIndex;
    };

    this.contextGL = gl;
  };

/**
 * Initialize GL shader program
 */
YUVCanvas.prototype.initProgram = function() {
    var gl = this.contextGL;

  var vertexShaderScript;
  var fragmentShaderScript;

  if (this.type === "yuv420"){

    vertexShaderScript = [
      'attribute vec4 vertexPos;',
      'attribute vec4 texturePos;',
      'attribute vec4 uTexturePos;',
      'attribute vec4 vTexturePos;',
      'varying vec2 textureCoord;',
      'varying vec2 uTextureCoord;',
      'varying vec2 vTextureCoord;',

      'void main()',
      '{',
      '  gl_Position = vertexPos;',
      '  textureCoord = texturePos.xy;',
      '  uTextureCoord = uTexturePos.xy;',
      '  vTextureCoord = vTexturePos.xy;',
      '}'
    ].join('\n');

    fragmentShaderScript = [
      'precision highp float;',
      'varying highp vec2 textureCoord;',
      'varying highp vec2 uTextureCoord;',
      'varying highp vec2 vTextureCoord;',
      'uniform sampler2D ySampler;',
      'uniform sampler2D uSampler;',
      'uniform sampler2D vSampler;',
      'uniform mat4 YUV2RGB;',

      'void main(void) {',
      '  highp float y = texture2D(ySampler,  textureCoord).r;',
      '  highp float u = texture2D(uSampler,  uTextureCoord).r;',
      '  highp float v = texture2D(vSampler,  vTextureCoord).r;',
      '  gl_FragColor = vec4(y, u, v, 1) * YUV2RGB;',
      '}'
    ].join('\n');

  }else if (this.type === "yuv422"){
    vertexShaderScript = [
      'attribute vec4 vertexPos;',
      'attribute vec4 texturePos;',
      'varying vec2 textureCoord;',

      'void main()',
      '{',
      '  gl_Position = vertexPos;',
      '  textureCoord = texturePos.xy;',
      '}'
    ].join('\n');

    fragmentShaderScript = [
      'precision highp float;',
      'varying highp vec2 textureCoord;',
      'uniform sampler2D sampler;',
      'uniform highp vec2 resolution;',
      'uniform mat4 YUV2RGB;',

      'void main(void) {',

      '  highp float texPixX = 1.0 / resolution.x;',
      '  highp float logPixX = 2.0 / resolution.x;', // half the resolution of the texture
      '  highp float logHalfPixX = 4.0 / resolution.x;', // half of the logical resolution so every 4th pixel
      '  highp float steps = floor(textureCoord.x / logPixX);',
      '  highp float uvSteps = floor(textureCoord.x / logHalfPixX);',
      '  highp float y = texture2D(sampler, vec2((logPixX * steps) + texPixX, textureCoord.y)).r;',
      '  highp float u = texture2D(sampler, vec2((logHalfPixX * uvSteps), textureCoord.y)).r;',
      '  highp float v = texture2D(sampler, vec2((logHalfPixX * uvSteps) + texPixX + texPixX, textureCoord.y)).r;',

      '  gl_FragColor = vec4(y, u, v, 1.0) * YUV2RGB;',
      '}'
    ].join('\n');
  };

  var YUV2RGB = [];

  if (this.conversionType == "rec709") {
      // ITU-T Rec. 709
      YUV2RGB = [
          1.16438,  0.00000,  1.79274, -0.97295,
          1.16438, -0.21325, -0.53291,  0.30148,
          1.16438,  2.11240,  0.00000, -1.13340,
          0, 0, 0, 1,
      ];
  } else {
      // assume ITU-T Rec. 601
      YUV2RGB = [
          1.16438,  0.00000,  1.59603, -0.87079,
          1.16438, -0.39176, -0.81297,  0.52959,
          1.16438,  2.01723,  0.00000, -1.08139,
          0, 0, 0, 1
      ];
  };

  var vertexShader = gl.createShader(gl.VERTEX_SHADER);
  gl.shaderSource(vertexShader, vertexShaderScript);
  gl.compileShader(vertexShader);
  if(!gl.getShaderParameter(vertexShader, gl.COMPILE_STATUS)) {
    console.log('Vertex shader failed to compile: ' + gl.getShaderInfoLog(vertexShader));
  }

  var fragmentShader = gl.createShader(gl.FRAGMENT_SHADER);
  gl.shaderSource(fragmentShader, fragmentShaderScript);
  gl.compileShader(fragmentShader);
  if(!gl.getShaderParameter(fragmentShader, gl.COMPILE_STATUS)) {
    console.log('Fragment shader failed to compile: ' + gl.getShaderInfoLog(fragmentShader));
  }

  var program = gl.createProgram();
  gl.attachShader(program, vertexShader);
  gl.attachShader(program, fragmentShader);
  gl.linkProgram(program);
  if(!gl.getProgramParameter(program, gl.LINK_STATUS)) {
    console.log('Program failed to compile: ' + gl.getProgramInfoLog(program));
  }

  gl.useProgram(program);

  var YUV2RGBRef = gl.getUniformLocation(program, 'YUV2RGB');
  gl.uniformMatrix4fv(YUV2RGBRef, false, YUV2RGB);

  this.shaderProgram = program;
  if (this.type === 'yuv422' && this.reusePlaneTextures) {
    this.resolutionLocation = gl.getUniformLocation(program, 'resolution');
    this.lastResolutionWidth = null;
    this.lastResolutionHeight = null;
  }
};

/**
 * Initialize vertex buffers and attach to shader program
 */
YUVCanvas.prototype.initBuffers = function() {
  var gl = this.contextGL;
  var program = this.shaderProgram;

  var vertexPosBuffer = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, vertexPosBuffer);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([1, 1, -1, 1, 1, -1, -1, -1]), gl.STATIC_DRAW);

  var vertexPosRef = gl.getAttribLocation(program, 'vertexPos');
  gl.enableVertexAttribArray(vertexPosRef);
  gl.vertexAttribPointer(vertexPosRef, 2, gl.FLOAT, false, 0, 0);

  if (this.animationTime){

    var animationTime = this.animationTime;
    var timePassed = 0;
    var stepTime = 15;

    var aniFun = function(){

      timePassed += stepTime;
      var mul = ( 1 * timePassed ) / animationTime;

      if (timePassed >= animationTime){
        mul = 1;
      }else{
        setTimeout(aniFun, stepTime);
      };

      var neg = -1 * mul;
      var pos = 1 * mul;

      var vertexPosBuffer = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, vertexPosBuffer);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([pos, pos, neg, pos, pos, neg, neg, neg]), gl.STATIC_DRAW);

      var vertexPosRef = gl.getAttribLocation(program, 'vertexPos');
      gl.enableVertexAttribArray(vertexPosRef);
      gl.vertexAttribPointer(vertexPosRef, 2, gl.FLOAT, false, 0, 0);

      try{
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      }catch(e){};

    };
    aniFun();

  };



  this.initCoordinateBuffer('texturePos', 'texturePosBuffer', 'yCoords');
  if (this.type === "yuv420") {
    this.initCoordinateBuffer('uTexturePos', 'uTexturePosBuffer', 'uCoords');
    this.initCoordinateBuffer('vTexturePos', 'vTexturePosBuffer', 'vCoords');
  }
};

YUVCanvas.prototype.initCoordinateBuffer = function(attribute, bufferKey, coordsKey) {
  var gl = this.contextGL;
  var buffer = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([1, 0, 0, 0, 1, 1, 0, 1]), gl.STATIC_DRAW);

  var ref = gl.getAttribLocation(this.shaderProgram, attribute);
  gl.enableVertexAttribArray(ref);
  gl.vertexAttribPointer(ref, 2, gl.FLOAT, false, 0, 0);

  this[bufferKey] = buffer;
  this[coordsKey] = { right: 1, bottom: 1,
      values: new Float32Array([1, 0, 0, 0, 1, 1, 0, 1]) };
};

/**
 * Initialize GL textures and attach to shader program
 */
YUVCanvas.prototype.initTextures = function() {
  if (this.type === "yuv420") {
    this.initPlaneTexture('ySampler', 0, 'yTextureRef', 'yTextureSize');
    this.initPlaneTexture('uSampler', 1, 'uTextureRef', 'uTextureSize');
    this.initPlaneTexture('vSampler', 2, 'vTextureRef', 'vTextureSize');
  } else if (this.type === "yuv422") {
    this.initPlaneTexture('sampler', 0, 'textureRef', 'yTextureSize');
  }
};

YUVCanvas.prototype.initPlaneTexture = function(sampler, unit, textureKey, sizeKey) {
  var gl = this.contextGL;
  var texture = this.initTexture();
  gl.uniform1i(gl.getUniformLocation(this.shaderProgram, sampler), unit);
  this[textureKey] = texture;
  if (this.reusePlaneTextures) this[sizeKey] = { width: 0, height: 0, reuseFrames: 0 };
};

/**
 * Create and configure a single texture
 */
YUVCanvas.prototype.initTexture = function() {
    var gl = this.contextGL;

    var textureRef = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, textureRef);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.bindTexture(gl.TEXTURE_2D, null);

    return textureRef;
};

/**
 * Draw picture data to the canvas.
 * If this object is using WebGL, the data must be an I420 formatted ArrayBuffer,
 * Otherwise, data must be an RGBA formatted ArrayBuffer.
 */
YUVCanvas.prototype.drawNextOutputPicture = function(width, height, croppingParams, data) {
    var gl = this.contextGL;

    if(gl) {
        this.drawNextOuptutPictureGL(width, height, croppingParams, data);
    } else {
        this.drawNextOuptutPictureRGBA(width, height, croppingParams, data);
    }
};



/**
 * Draw next output picture using ARGB data on a 2d canvas.
 */
YUVCanvas.prototype.drawNextOuptutPictureRGBA = function(width, height, croppingParams, data) {
    var ctx = this.canvasElement.getContext('2d');
    var imageData = ctx.getImageData(0, 0, width, height);
    imageData.data.set(data);
    // This fallback has always drawn the complete image (cropping was disabled).
    ctx.putImageData(imageData, 0, 0);
};

  return YUVCanvas;

}));